package logic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import neton.core.component.NetonLifecycle
import neton.core.http.HttpContext
import neton.core.http.RouteInterceptor
import neton.core.interfaces.SecurityAttributes
import neton.logging.Logger
import security.RealmIdentity
import kotlin.time.Clock

/**
 * 访问 IP 记录器：around 拦截器（在安全之后运行，能拿到已认证的 [RealmIdentity] + 可信 clientAddress
 * + User-Agent；completion 观察者拿不到 ssn/UA，故必须用 around）。
 *
 * 请求路径上只做「读身份 → 入队」，绝不阻塞：所有 DB I/O 交给单 worker 串行处理（镜像 system 的
 * AuditWorker：有界 Channel + SupervisorJob/Default + 优雅 drain）。worker 内维护按 ssn 归集的
 * 有界 FIFO 缓存：
 *  - 同 IP：节流刷新 last_seen（[TOUCH_INTERVAL_MS]），不追加；
 *  - IP 变化 / 无锚点：追加一条 kind=access，客户端类型沿用会话登录值，缺失时按 UA 推断。
 *
 * 缓存只是优化：未命中时回查 [AccountAccessSessionLogic.latestForSession]，DB 才是 IP 变化判定的
 * 真源，所以淘汰绝不会漏记一次 IP 变化。被安全/限流拒绝的请求在 around 之前就被挡下，不产生记录。
 */
internal class AccessSessionRecorder(
    private val logger: Logger,
    private val sessions: AccountAccessSessionLogic,
) : RouteInterceptor, NetonLifecycle {

    private val queue = Channel<AccessEvent>(256)
    private val workerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var worker: Job? = null

    /** 单 worker 串行访问，无需锁；remove+reinsert 刷新近期性，超上限淘汰最久未用会话。 */
    private val cache = LinkedHashMap<String, CachedSession>()

    override suspend fun intercept(context: HttpContext, next: suspend () -> Any?): Any? {
        val identity = context.getAttribute(SecurityAttributes.IDENTITY) as? RealmIdentity
        if (identity != null && identity.realm == AccountAccessSessionLogic.REALM) {
            val ssn = identity.sessionId
            val ip = context.request.clientAddress
            // 回环=console SSR 内部校验调用（带用户令牌但不转发 XFF，解析为 peer 回环），非真实客户端访问；记录会在公网 IP 与回环间来回追加噪声。
            if (!ssn.isNullOrBlank() && !isLoopback(ip)) {
                val event = AccessEvent(
                    userId = identity.userId.value.toLong(),
                    sessionId = ssn,
                    ip = ip,
                    userAgent = context.request.userAgent,
                    now = Clock.System.now().toEpochMilliseconds(),
                )
                if (queue.trySend(event).isFailure) logger.warn("account.access_session.queue_rejected")
            }
        }
        return next()
    }

    override suspend fun start() {
        worker = workerScope.launch {
            for (event in queue) {
                try {
                    handle(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn("account.access_session.write_failed", mapOf("error" to (e.message ?: "")))
                }
            }
        }
    }

    override suspend fun stop() {
        queue.close()
        try {
            if (withTimeoutOrNull(5_000) { worker?.join(); true } != true) logger.warn("account.access_session.drain_timeout")
        } finally {
            workerScope.cancel()
        }
    }

    private suspend fun handle(event: AccessEvent) {
        val ip = event.ip.cleaned()
        val cached = cache[event.sessionId]
        if (cached != null) {
            if (cached.ip == ip) {
                if (event.now - cached.lastTouch >= TOUCH_INTERVAL_MS) {
                    sessions.touchLastSeen(cached.rowId, event.now)
                    cached.lastTouch = event.now
                }
                return
            }
            val id = sessions.appendAccess(event.userId, event.sessionId, cached.clientType, event.ip, event.userAgent)
            remember(event.sessionId, CachedSession(id, ip, cached.clientType, event.now))
            return
        }
        val latest = sessions.latestForSession(event.sessionId)
        if (latest != null && latest.ip == ip) {
            if (event.now - latest.lastSeenAt >= TOUCH_INTERVAL_MS) sessions.touchLastSeen(latest.id, event.now)
            remember(event.sessionId, CachedSession(latest.id, ip, latest.clientType, event.now))
            return
        }
        val clientType = latest?.clientType ?: AccountAccessSessionLogic.clientTypeOf(null, event.userAgent)
        val id = sessions.appendAccess(event.userId, event.sessionId, clientType, event.ip, event.userAgent)
        remember(event.sessionId, CachedSession(id, ip, clientType, event.now))
    }

    private fun remember(ssn: String, value: CachedSession) {
        cache.remove(ssn)
        cache[ssn] = value
        while (cache.size > CACHE_CAP) {
            val oldest = cache.keys.firstOrNull() ?: break
            cache.remove(oldest)
        }
    }

    private fun String?.cleaned(): String? = this?.trim()?.takeIf(String::isNotEmpty)?.take(64)

    /** 回环地址（127.0.0.0/8、::1，含 v4-mapped 与可选端口）——见 [intercept] 注释。 */
    private fun isLoopback(ip: String?): Boolean {
        val s = ip?.trim()?.lowercase()?.substringBefore('%')?.takeIf { it.isNotEmpty() } ?: return false
        val host = when {
            s.startsWith("[") -> s.substringAfter('[').substringBefore(']')
            s.count { it == ':' } == 1 -> s.substringBefore(':')
            else -> s
        }
        val v4 = host.removePrefix("::ffff:")
        return host == "::1" || host == "0:0:0:0:0:0:0:1" || v4.startsWith("127.")
    }

    private data class AccessEvent(val userId: Long, val sessionId: String, val ip: String, val userAgent: String?, val now: Long)
    private class CachedSession(val rowId: Long, val ip: String?, val clientType: String, var lastTouch: Long)

    companion object {
        /** 同 IP 连续访问最多每 60s 刷新一次 last_seen，避免高频轮询打爆 DB。 */
        const val TOUCH_INTERVAL_MS = 60_000L
        const val CACHE_CAP = 4096
    }
}