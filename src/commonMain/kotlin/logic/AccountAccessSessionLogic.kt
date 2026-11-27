package logic

import contract.core.IpRegionResolver
import controller.app.account.dto.AccountAccessSessionVO
import dto.PageResponse
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import neton.database.api.DbContext
import neton.logging.Logger
import security.SessionRevocation
import kotlin.time.Clock

/**
 * 账号活跃会话台账（console「活跃会话管理」）。
 *
 * 记录粒度（用户拍板）：登录落一条 `kind=login` 锚点行；登录后**访问 IP 变化**再追加一条
 * `kind=access`；同一 IP 连续访问只刷新 `last_seen_at`，不追加。每行是一次 (会话 ssn, IP) 观测，
 * append-only。注销按 ssn 精确吊销（复用 system 的 [SessionRevocation]），并把该 ssn 的所有行
 * 标记 `revoked=1`。
 *
 * 落库沿用 [AccountLoginDeviceLogic] 的 raw-SQL 逃生口：登录锚点 best-effort（失败只告警，绝不
 * 让已签发的 token 变成客户端看见的登录失败）；访问追加由 [AccessSessionRecorder] 的单 worker
 * 串行调用，失败抛出由 worker 记警。归属地写入时反查一次并落库，分页读取不再重复反查。
 */
class AccountAccessSessionLogic(
    private val log: Logger,
    private val db: DbContext,
    private val revocation: SessionRevocation,
    private val ipRegions: IpRegionResolver? = null,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    companion object {
        const val REALM = "account"
        const val KIND_LOGIN = "login"
        const val KIND_ACCESS = "access"

        /** 吊销标记保留到会话最长令牌过期（refresh 一年），与 BuiltinAccountIdentityAdapter 一致。 */
        const val REVOKE_TTL_SECONDS = 31536000L

        /** ssn 是 [SessionRevocation.newId] 产生的 128 位十六进制（32 个小写 hex 字符）。 */
        fun isSessionId(value: String): Boolean =
            value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' }

        /**
         * 客户端类型：优先用登录设备自报的 platform（console=web、Android=android、iOS=ios），
         * 缺失时按 User-Agent 兜底推断。纯函数，便于单测。
         */
        fun clientTypeOf(platform: String?, userAgent: String?): String {
            val p = platform?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (p != null) return when {
                "android" in p -> "android"
                "ios" == p || "iphone" in p || "ipad" in p -> "ios"
                "harmony" in p -> "harmony"
                "web" in p -> "web"
                else -> p.take(32)
            }
            val ua = userAgent?.lowercase().orEmpty()
            return when {
                "android" in ua -> "android"
                "iphone" in ua || "ipad" in ua -> "ios"
                ua.isNotEmpty() -> "web"
                else -> "unknown"
            }
        }
    }

    /** 登录锚点行：每次登录（新 ssn）落一条 kind=login。best-effort，不阻断登录。 */
    suspend fun recordLogin(userId: Long, sessionId: String?, platform: String?, ip: String?) {
        val ssn = sessionId.cleaned(64) ?: return
        val address = ip.cleaned(64)
        val ts = now()
        runCatching {
            db.execute(
                """
                INSERT INTO account_access_sessions
                    (user_id, session_id, client_type, ip, region, user_agent, kind, revoked, created_at, last_seen_at)
                VALUES (:userId, :ssn, :clientType, :ip, :region, NULL, :kind, 0, :ts, :ts)
                """.trimIndent(),
                mapOf(
                    "userId" to userId, "ssn" to ssn,
                    "clientType" to clientTypeOf(platform, null),
                    "ip" to address, "region" to regionOf(address),
                    "kind" to KIND_LOGIN, "ts" to ts,
                ),
            )
        }.onFailure { error ->
            log.warn(
                "account.access_session.login_record_failed",
                mapOf("userId" to userId, "error" to (error.message ?: "")),
            )
        }
    }

    /** 访问 IP 变化（或无锚点）时追加一条 kind=access，返回新行 id。由 recorder 单 worker 串行调用。 */
    suspend fun appendAccess(userId: Long, sessionId: String, clientType: String, ip: String?, userAgent: String?): Long {
        val address = ip.cleaned(64)
        val ts = now()
        return db.fetchAll(
            """
            INSERT INTO account_access_sessions
                (user_id, session_id, client_type, ip, region, user_agent, kind, revoked, created_at, last_seen_at)
            VALUES (:userId, :ssn, :clientType, :ip, :region, :ua, :kind, 0, :ts, :ts)
            RETURNING id
            """.trimIndent(),
            mapOf(
                "userId" to userId, "ssn" to sessionId.cleaned(64),
                "clientType" to clientType.take(32), "ip" to address, "region" to regionOf(address),
                "ua" to userAgent.cleaned(512), "kind" to KIND_ACCESS, "ts" to ts,
            ),
        ).first().long("id")
    }

    /** 同一 IP 连续访问：只刷新最近活跃时间。 */
    suspend fun touchLastSeen(id: Long, ts: Long) {
        db.execute(
            "UPDATE account_access_sessions SET last_seen_at = :ts WHERE id = :id",
            mapOf("ts" to ts, "id" to id),
        )
    }

    /** 某会话最近一行（IP 变化判定的锚点）；无则 null。 */
    suspend fun latestForSession(sessionId: String): Latest? =
        db.fetchAll(
            """
            SELECT id, ip, client_type, last_seen_at
            FROM account_access_sessions
            WHERE session_id = :ssn
            ORDER BY created_at DESC, id DESC
            LIMIT 1
            """.trimIndent(),
            mapOf("ssn" to sessionId),
        ).firstOrNull()?.let { row ->
            Latest(row.long("id"), row.stringOrNull("ip"), row.string("client_type"), row.long("last_seen_at"))
        }

    data class Latest(val id: Long, val ip: String?, val clientType: String, val lastSeenAt: Long)

    /** 本人的会话流水分页，newest first；[currentSsn] 用于打「当前」徽章。 */
    suspend fun page(userId: Long, pageNo: Int, pageSize: Int, currentSsn: String?): PageResponse<AccountAccessSessionVO> {
        val page = pageNo.coerceAtLeast(1)
        val size = pageSize.coerceIn(1, 100)
        val total = db.fetchAll(
            "SELECT COUNT(*) AS c FROM account_access_sessions WHERE user_id = :userId",
            mapOf("userId" to userId),
        ).first().long("c")
        if (total == 0L) return PageResponse(emptyList(), 0, page, size, 0)
        val list = db.fetchAll(
            """
            SELECT id, session_id, client_type, ip, region, kind, created_at, last_seen_at,
                   CASE WHEN revoked = 1 OR EXISTS (
                       SELECT 1 FROM account_access_sessions marked
                       WHERE marked.user_id = observation.user_id
                         AND marked.session_id = observation.session_id AND marked.revoked = 1
                   ) THEN 1 ELSE 0 END AS revoked
            FROM account_access_sessions observation
            WHERE user_id = :userId
            ORDER BY created_at DESC, id DESC
            LIMIT :limit OFFSET :offset
            """.trimIndent(),
            mapOf("userId" to userId, "limit" to size, "offset" to (page - 1) * size),
        ).map { row ->
            val ssn = row.string("session_id")
            AccountAccessSessionVO(
                id = row.long("id"),
                sessionId = ssn,
                clientType = row.string("client_type"),
                ip = row.stringOrNull("ip"),
                region = row.stringOrNull("region"),
                kind = row.string("kind"),
                revoked = row.long("revoked") != 0L,
                current = currentSsn != null && ssn == currentSsn,
                createdAt = row.long("created_at"),
                lastSeenAt = row.long("last_seen_at"),
            )
        }
        val totalPages = ((total + size - 1) / size).toInt()
        return PageResponse(list, total, page, size, totalPages)
    }

    /**
     * 注销会话：只处理**属于本人**的 ssn（参数化 IN，绝不拼接用户值），逐个精确吊销并把台账行标记。
     * 非本人的 ssn 静默跳过（不暴露其存在性）。返回实际吊销的会话数。
     *
     * 精确吊销依赖 Redis（[SessionRevocation.available]）；未装配时无法只踢一个会话，直接报错，
     * 而不是退回到「作废该用户全部会话」那种过宽的操作。
     */
    suspend fun revoke(userId: Long, sessionIds: List<String>): Int {
        val cleaned = sessionIds.mapNotNull { it.trim().takeIf(::isSessionId) }.distinct()
        if (cleaned.isEmpty()) return 0
        // 先做归属校验：只处理属于本人的 ssn（参数化 IN，绝不拼接用户值）。非本人的 ssn 静默跳过，
        // 不暴露其存在性；没有可注销的会话时直接返回 0，与 Redis 是否装配无关。
        val placeholders = cleaned.mapIndexed { index, _ -> ":s$index" }
        val params = mutableMapOf<String, Any?>("userId" to userId)
        cleaned.forEachIndexed { index, ssn -> params["s$index"] = ssn }
        val owned = db.fetchAll(
            "SELECT DISTINCT session_id FROM account_access_sessions " +
                "WHERE user_id = :userId AND session_id IN (${placeholders.joinToString(",")})",
            params,
        ).map { it.string("session_id") }
        if (owned.isEmpty()) return 0
        // 确有本人的会话要注销时才要求精确吊销能力：无 Redis 无法只踢一个会话，直接报错，
        // 而不是退回到「作废该用户全部会话」那种过宽的操作。
        if (!revocation.available) {
            throw HttpException(NetonErrorCode.SERVICE_UNAVAILABLE, AccountErrorCodes.SESSION_REVOKE_UNAVAILABLE)
        }
        var revoked = 0
        for (ssn in owned) {
            // 先吊销（权威），再标记台账（展示）；标记失败也不影响会话已失效。
            if (revocation.revokeSessionIfActive(REALM, ssn, REVOKE_TTL_SECONDS)) revoked++
            db.execute(
                "UPDATE account_access_sessions SET revoked = 1 WHERE user_id = :userId AND session_id = :ssn",
                mapOf("userId" to userId, "ssn" to ssn),
            )
        }
        log.info("account.access_session.revoked", mapOf("userId" to userId, "count" to revoked))
        return revoked
    }

    private suspend fun regionOf(ip: String?): String? {
        val address = ip?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val region = ipRegions?.region(address) ?: return null
        return listOfNotNull(region.country, region.province, region.city).distinct().joinToString(" ").ifBlank { region.display }
    }

    private fun String?.cleaned(maxLength: Int): String? =
        this?.trim()?.takeIf(String::isNotEmpty)?.take(maxLength)
}
