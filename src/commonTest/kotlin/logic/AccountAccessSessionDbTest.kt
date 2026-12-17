@file:OptIn(neton.core.annotations.InternalNetonApi::class)

package logic

import contract.core.IpRegion
import contract.core.IpRegionResolver
import init.generated.AccountMigrationResources
import init.generated.InfraMigrationResources
import init.generated.SystemMigrationResources
import kotlinx.coroutines.runBlocking
import neton.core.config.getEnv
import neton.core.http.Cookie
import neton.core.http.Headers
import neton.core.http.HttpContext
import neton.core.http.HttpException
import neton.core.http.HttpMethod
import neton.core.http.HttpRequest
import neton.core.http.HttpResponse
import neton.core.http.HttpSession
import neton.core.http.NetonErrorCode
import neton.core.http.Parameters
import neton.core.interfaces.SecurityAttributes
import neton.core.module.MigrationDialect
import neton.database.adapter.sqlx.SqlxDatabase
import neton.database.api.DbContext
import neton.database.config.DatabaseConfig
import neton.database.config.DatabaseDriver
import neton.database.dbContext
import neton.database.migration.MigrationCommand
import neton.database.migration.MigrationConfig
import neton.database.migration.MigrationEngine
import neton.database.migration.MigrationResult
import neton.logging.Fields
import neton.logging.Logger
import neton.redis.DefaultRedisClient
import neton.redis.RedisConfig
import neton.security.identity.UserId
import security.RealmIdentity
import security.SessionRevocation
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 活跃会话台账的真实数据库契约：临时库里跑 system + infra + account 的真实迁移（含 V003），驱动真实的
 * [AccountAccessSessionLogic] 与 [AccessSessionRecorder]。
 *
 * 覆盖：登录锚点 / 访问 IP 变化追加 / 同 IP 只刷新 / 分页排序与「当前」徽章 / 用户隔离 / 归属地反查；
 * 注销的归属安全门（非本人静默跳过、无 Redis 拒绝精确吊销而绝不退回全端退出）；以及 recorder 的
 * around 语义（每请求恰好放行一次）、缓存未命中回查 DB（淘汰绝不漏记一次 IP 变化）。
 *
 * 需要 `ACCOUNT_DB_URI`（PostgreSQL，角色须有 CREATEDB）；未设置时整组跳过。精确吊销落 Redis 的部分
 * 额外 opt-in：设置 `NETON_ACCESS_TEST_REDIS_PORT`（本机 Redis 端口）才跑，否则只验归属门。
 */
class AccountAccessSessionDbTest {

    private object Quiet : Logger {
        override fun trace(msg: String, fields: Fields) {}
        override fun debug(msg: String, fields: Fields) {}
        override fun info(msg: String, fields: Fields) {}
        override fun warn(msg: String, fields: Fields, cause: Throwable?) {}
        override fun error(msg: String, fields: Fields, cause: Throwable?) {}
    }

    private fun withDb(block: suspend (DbContext) -> Unit) {
        val adminUri = getEnv("ACCOUNT_DB_URI")?.takeIf { it.isNotBlank() } ?: run {
            println("AccountAccessSessionDbTest skipped: ACCOUNT_DB_URI not set")
            return
        }
        val tempDb = "accsess_" + SessionRevocation.newId().take(12)
        val tempUri = withDatabaseName(adminUri, tempDb)
        onDatabase(adminUri) { it.execute("CREATE DATABASE $tempDb") }
        try {
            onDatabase(tempUri) { db ->
                migrate(db)
                block(db)
            }
        } finally {
            onDatabase(adminUri) {
                it.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = :d AND pid <> pg_backend_pid()", mapOf("d" to tempDb))
                it.execute("DROP DATABASE IF EXISTS $tempDb")
            }
        }
    }

    private fun withDatabaseName(uri: String, database: String): String {
        val queryStart = uri.indexOf('?').let { if (it < 0) uri.length else it }
        val base = uri.substring(0, queryStart)
        return base.substring(0, base.lastIndexOf('/') + 1) + database + uri.substring(queryStart)
    }

    private fun onDatabase(uri: String, block: suspend (DbContext) -> Unit) {
        SqlxDatabase.initialize(DatabaseConfig(driver = DatabaseDriver.POSTGRESQL, uri = uri))
        try {
            runBlocking { block(dbContext()) }
        } finally {
            runBlocking { SqlxDatabase.close() }
        }
    }

    private suspend fun migrate(db: DbContext) {
        val engine = MigrationEngine(db, MigrationConfig(dialect = MigrationDialect.POSTGRESQL))
        // Validate the complete migration history in a single plan.
        val sources = SystemMigrationResources.sources + InfraMigrationResources.sources + AccountMigrationResources.sources
        when (val r = engine.run(MigrationCommand.UP, sources)) {
            is MigrationResult.Up -> if (!r.ok) fail("migration failed at ${r.failedAt}")
            else -> fail("unexpected migration result: $r")
        }
    }

    // ---- 注入的归属地解析器：证明 regionOf 的拼接 / 去重 / 兜底 / null 语义 ----
    private val regions = IpRegionResolver { ip ->
        when (ip) {
            "1.1.1.1" -> IpRegion(countryCode = "CN", country = "中国", province = "广东", city = "深圳", display = "广东")
            "2.2.2.2" -> IpRegion(display = "未知") // 结构化字段全 null → regionOf 兜底到 display
            "5.5.5.5" -> IpRegion(country = "北京", province = "北京", display = "北京") // country==province → distinct 去重
            else -> null // 解析器给不出结论 → 不写属地
        }
    }

    @Test
    fun `login anchor ip-change append touch ordering current badge pagination and region`() = withDb { db ->
        var now = 1_000L
        val logic = AccountAccessSessionLogic(Quiet, db, SessionRevocation(null), regions, now = { now })
        val ssnA = SessionRevocation.newId()
        val ssnB = SessionRevocation.newId()

        // 登录锚点：kind=login，当前会话打徽章，归属地按 IP 反查落库。
        logic.recordLogin(7, ssnA, "web", "1.1.1.1")
        val p1 = logic.page(7, 1, 20, ssnA)
        assertEquals(1L, p1.total)
        assertEquals("login", p1.list[0].kind)
        assertTrue(p1.list[0].current)
        assertFalse(p1.list[0].revoked)
        assertEquals("web", p1.list[0].clientType)
        assertEquals("中国 广东 深圳", p1.list[0].region)
        assertEquals(1_000L, p1.list[0].createdAt)

        // 访问 IP 变化 → 追加 kind=access；latestForSession 指向最新行。
        now = 2_000L
        val id2 = logic.appendAccess(7, ssnA, "web", "2.2.2.2", "Mozilla/5.0")
        val latest = logic.latestForSession(ssnA)!!
        assertEquals(id2, latest.id)
        assertEquals("2.2.2.2", latest.ip)
        assertEquals("web", latest.clientType)
        // 结构化字段全 null 时兜底到 display。
        assertEquals("未知", logic.page(7, 1, 20, ssnA).list.first { it.id == id2 }.region)

        // 同 IP 连续访问只刷新 last_seen，不追加。
        now = 3_000L
        logic.touchLastSeen(id2, 3_000L)
        assertEquals(3_000L, logic.latestForSession(ssnA)!!.lastSeenAt)
        assertEquals(2L, logic.page(7, 1, 20, ssnA).total)

        // 排序 newest first；同一 ssn 的两行都打「当前」徽章。
        val p2 = logic.page(7, 1, 20, ssnA)
        assertEquals(listOf("access", "login"), p2.list.map { it.kind })
        assertTrue(p2.list.all { it.current })

        // 第二个会话（ssnB）登录：currentSsn=ssnA 时只有 ssnA 的行是当前。
        now = 4_000L
        logic.recordLogin(7, ssnB, "android", "3.3.3.3")
        val p3 = logic.page(7, 1, 20, ssnA)
        assertEquals(3L, p3.total)
        assertEquals(listOf(false, true, true), p3.list.map { it.current }) // ssnB(4000) ssnA-access(2000) ssnA-login(1000)
        assertEquals("android", p3.list[0].clientType)
        assertNull(p3.list[0].region) // 3.3.3.3 解析器返回 null → 不写属地
        // currentSsn=null → 没有「当前」徽章。
        assertTrue(logic.page(7, 1, 20, null).list.none { it.current })

        // 用户隔离：别人看不到我的流水。
        assertEquals(0L, logic.page(8, 1, 20, null).total)

        // 分页：size=2 → 两页；页码 / 页长收敛到合法区间。
        val pg1 = logic.page(7, 1, 2, ssnA)
        assertEquals(2, pg1.list.size); assertEquals(3L, pg1.total); assertEquals(2, pg1.totalPages)
        assertEquals(1, logic.page(7, 2, 2, ssnA).list.size)
        assertEquals(1, logic.page(7, 1, 0, null).size)     // pageSize 0 → 1
        assertEquals(100, logic.page(7, 1, 1000, null).size) // pageSize 1000 → 100
        assertEquals(1, logic.page(7, 0, 20, null).page)     // pageNo 0 → 1

        // country==province 去重；空 / 空白 ssn 不落库。
        val id5 = logic.appendAccess(7, ssnA, "web", "5.5.5.5", null)
        assertEquals("北京", logic.page(7, 1, 20, null).list.first { it.id == id5 }.region)
        val before = logic.page(7, 1, 20, null).total
        logic.recordLogin(7, null, "web", "9.9.9.9")
        logic.recordLogin(7, "   ", "web", "9.9.9.9")
        assertEquals(before, logic.page(7, 1, 20, null).total)
    }

    @Test
    fun `revoke ownership gate skips foreign and unknown and refuses precise revoke without redis`() = withDb { db ->
        val logic = AccountAccessSessionLogic(Quiet, db, SessionRevocation(null), now = { 1_000L })
        val mine = SessionRevocation.newId()
        val foreign = SessionRevocation.newId()
        logic.recordLogin(7, mine, "web", "1.1.1.1")
        logic.recordLogin(8, foreign, "web", "2.2.2.2")

        // 非本人的合法 ssn → 静默跳过返回 0，不抛错，也不动别人的行（不暴露其存在性）。
        assertEquals(0, logic.revoke(7, listOf(foreign)))
        assertFalse(logic.page(8, 1, 20, null).list[0].revoked)
        // 未知的合法 ssn / 非法格式 / 空列表 → 0（非法值在入库前就被过滤）。
        assertEquals(0, logic.revoke(7, listOf(SessionRevocation.newId())))
        assertEquals(0, logic.revoke(7, listOf("garbage", "", "'; DROP TABLE account_access_sessions;--")))
        assertEquals(0, logic.revoke(7, emptyList()))

        // 本人的会话但无 Redis → 拒绝精确吊销（503），绝不退回「作废该用户全部会话」，行也不被标记。
        val e = assertFailsWith<HttpException> { logic.revoke(7, listOf(mine)) }
        assertEquals(NetonErrorCode.SERVICE_UNAVAILABLE, e.code)
        assertEquals(AccountErrorCodes.SESSION_REVOKE_UNAVAILABLE, e.message)
        assertFalse(logic.page(7, 1, 20, null).list[0].revoked)
        // 混合本人 + 别人：仍因本人非空而 503，别人的行不受影响。
        assertFailsWith<HttpException> { logic.revoke(7, listOf(foreign, mine)) }
        assertFalse(logic.page(8, 1, 20, null).list[0].revoked)
    }

    @Test
    fun `revoke marks own rows and revokes session in redis with batch and foreign isolation`() = withDb { db ->
        val port = getEnv("NETON_ACCESS_TEST_REDIS_PORT")?.toIntOrNull() ?: run {
            println("revoke-with-redis portion skipped: NETON_ACCESS_TEST_REDIS_PORT not set")
            return@withDb
        }
        val redis = DefaultRedisClient(RedisConfig(host = "127.0.0.1", port = port, keyPrefix = "accsess${Random.nextInt(1_000_000)}"))
        try {
            val revocation = SessionRevocation(redis)
            val logic = AccountAccessSessionLogic(Quiet, db, revocation, now = { 1_000L })
            val s1 = SessionRevocation.newId()
            val s2 = SessionRevocation.newId()
            val foreign = SessionRevocation.newId()
            logic.recordLogin(7, s1, "web", "1.1.1.1")
            logic.appendAccess(7, s1, "web", "2.2.2.2", "UA") // s1 有两行
            logic.recordLogin(7, s2, "android", "3.3.3.3")
            logic.recordLogin(8, foreign, "web", "4.4.4.4")

            // 注销 s1：两行一起标记，Redis 精确吊销；s2 不受影响。
            assertEquals(1, logic.revoke(7, listOf(s1)))
            assertTrue(revocation.isRevoked("account", s1))
            // An access accepted before revocation may reach the recorder afterwards.
            val late = logic.appendAccess(7, s1, "web", "5.5.5.5", "UA")
            assertTrue(logic.page(7, 1, 1, null).list.single().let { it.id == late && it.revoked })
            assertTrue(logic.page(7, 1, 20, null).list.filter { it.sessionId == s1 }.all { it.revoked })
            assertFalse(revocation.isRevoked("account", s2))
            assertTrue(logic.page(7, 1, 20, null).list.filter { it.sessionId == s2 }.all { !it.revoked })

            // 批量 s2 + 别人：只注销本人的 s2，别人的会话与行都不动。
            assertEquals(1, logic.revoke(7, listOf(s2, foreign)))
            assertTrue(revocation.isRevoked("account", s2))
            assertFalse(revocation.isRevoked("account", foreign))
            assertFalse(logic.page(8, 1, 20, null).list[0].revoked)
            assertEquals(0, logic.revoke(7, listOf(foreign)))

            // 已经吊销的会话即使重复出现，也不再计入本次新增数。
            assertEquals(0, logic.revoke(7, listOf(s1, s1)))
        } finally {
            redis.close()
        }
    }

    @Test
    fun `recorder appends on ip change touches on same ip and ignores non-account or blank session`() = withDb { db ->
        val logic = AccountAccessSessionLogic(Quiet, db, SessionRevocation(null), now = { 1_000L })
        val ssn = SessionRevocation.newId()
        logic.recordLogin(7, ssn, "web", "1.1.1.1") // 锚点 IP=1.1.1.1

        val recorder = AccessSessionRecorder(Quiet, logic)
        recorder.start()
        var nextCalls = 0
        val next: suspend () -> Any? = { nextCalls++; "ok" }
        val account = RealmIdentity(UserId(7u), emptySet(), emptySet(), "account", ssn)

        recorder.intercept(ctx(account, req("1.1.1.1")), next) // 同锚点 IP → 不追加
        recorder.intercept(ctx(account, req("2.2.2.2")), next) // IP 变化 → 追加
        recorder.intercept(ctx(account, req("2.2.2.2")), next) // 同新 IP → 不追加
        recorder.intercept(ctx(RealmIdentity(UserId(7u), emptySet(), emptySet(), "admin", ssn), req("3.3.3.3")), next) // 非 account 域 → 忽略
        recorder.intercept(ctx(RealmIdentity(UserId(7u), emptySet(), emptySet(), "account", null), req("4.4.4.4")), next) // 空 ssn → 忽略
        recorder.stop() // 关闭队列并 drain worker

        assertEquals(5, nextCalls) // around：每个请求恰好放行一次（含被忽略的）
        val rows = logic.page(7, 1, 20, ssn)
        assertEquals(2L, rows.total) // 锚点 + 1 条 access
        assertEquals(listOf("access", "login"), rows.list.map { it.kind })
        assertEquals("2.2.2.2", rows.list[0].ip)
        assertEquals("web", rows.list[0].clientType) // 沿用会话登录时的客户端类型
    }

    @Test
    fun `recorder cache miss consults db so eviction never loses an ip change`() = withDb { db ->
        val logic = AccountAccessSessionLogic(Quiet, db, SessionRevocation(null), now = { 1_000L })
        val ssn = SessionRevocation.newId()
        logic.recordLogin(7, ssn, "web", "1.1.1.1")
        val next: suspend () -> Any? = { "ok" }
        val account = RealmIdentity(UserId(7u), emptySet(), emptySet(), "account", ssn)

        // 第一个 recorder 把 IP 推进到 2.2.2.2。
        AccessSessionRecorder(Quiet, logic).also { r ->
            r.start(); r.intercept(ctx(account, req("2.2.2.2")), next); r.stop()
        }
        assertEquals(2L, logic.page(7, 1, 20, null).total)

        // 全新 recorder（空缓存）看到同一 IP：必须回查 DB，判定未变化 → 不追加。
        AccessSessionRecorder(Quiet, logic).also { r ->
            r.start(); r.intercept(ctx(account, req("2.2.2.2")), next); r.stop()
        }
        assertEquals(2L, logic.page(7, 1, 20, null).total)

        // 全新 recorder 看到新 IP：即便缓存全冷也追加（淘汰绝不漏记一次 IP 变化）。
        AccessSessionRecorder(Quiet, logic).also { r ->
            r.start(); r.intercept(ctx(account, req("3.3.3.3")), next); r.stop()
        }
        assertEquals(3L, logic.page(7, 1, 20, null).total)
        assertEquals("3.3.3.3", logic.latestForSession(ssn)!!.ip)
    }

    @Test
    fun `recorder skips loopback so console ssr validation does not append noise rows`() = withDb { db ->
        val logic = AccountAccessSessionLogic(Quiet, db, SessionRevocation(null), now = { 1_000L })
        val ssn = SessionRevocation.newId()
        logic.recordLogin(7, ssn, "web", "36.232.42.146") // 真实公网登录锚点
        val recorder = AccessSessionRecorder(Quiet, logic)
        recorder.start()
        var nextCalls = 0
        val next: suspend () -> Any? = { nextCalls++; "ok" }
        val account = RealmIdentity(UserId(7u), emptySet(), emptySet(), "account", ssn)

        // console SSR 校验调用解析为回环：必须跳过，绝不在真实 IP 与回环之间来回追加噪声行。
        recorder.intercept(ctx(account, req("127.0.0.1")), next)
        recorder.intercept(ctx(account, req("::1")), next)
        recorder.intercept(ctx(account, req("127.0.0.1")), next)
        // 正控：真实公网 IP 变化仍要追加（证明不是恒跳过所有请求）。
        recorder.intercept(ctx(account, req("8.8.8.8")), next)
        recorder.stop()

        assertEquals(4, nextCalls) // around 语义：每个请求都恰好放行一次
        val rows = logic.page(7, 1, 20, ssn)
        assertEquals(2L, rows.total) // 锚点 + 1 条真实 IP 变化；三条回环全被滤掉（无修复时会是 5）
        assertEquals(listOf("access", "login"), rows.list.map { it.kind })
        assertEquals("8.8.8.8", rows.list[0].ip)
        assertTrue(rows.list.none { it.ip == "127.0.0.1" || it.ip == "::1" })
    }

    // ---- 最小 HTTP 假件：recorder 只读 IDENTITY 属性 + clientAddress + User-Agent ----
    private fun ctx(identity: RealmIdentity?, request: HttpRequest): HttpContext = FakeContext(identity, request)

    private fun req(ip: String, ua: String? = "Mozilla/5.0 (Macintosh)"): HttpRequest = FakeRequest(ip, ua)

    private class FakeHeaders(private val ua: String?) : Headers {
        override fun get(name: String): String? = if (name.equals("User-Agent", ignoreCase = true)) ua else null
        override fun getAll(name: String): List<String> = get(name)?.let { listOf(it) } ?: emptyList()
        override fun contains(name: String): Boolean = get(name) != null
        override fun names(): Set<String> = if (ua != null) setOf("User-Agent") else emptySet()
        override fun toMap(): Map<String, List<String>> = if (ua != null) mapOf("User-Agent" to listOf(ua)) else emptyMap()
    }

    private class FakeRequest(override val remoteAddress: String, ua: String?) : HttpRequest {
        override val method = HttpMethod.GET
        override val path = "/app/account/sessions/page"
        override val url = path
        override val version = "HTTP/1.1"
        override val headers: Headers = FakeHeaders(ua)
        override val queryParams: Parameters get() = error("unused")
        override val pathParams: Parameters get() = error("unused")
        override val cookies: Map<String, Cookie> = emptyMap()
        override val isSecure = true
        override suspend fun body(): ByteArray = error("unused")
        override suspend fun text(): String = error("unused")
        override suspend fun json(): Any = error("unused")
        override suspend fun form(): Parameters = error("unused")
    }

    private class FakeContext(identity: RealmIdentity?, req: HttpRequest) : HttpContext {
        override val traceId = "access-session-test"
        override val request: HttpRequest = req
        override val response: HttpResponse get() = error("unused")
        override val session: HttpSession get() = error("unused")
        override val attributes: MutableMap<String, Any> = mutableMapOf<String, Any>().apply {
            if (identity != null) put(SecurityAttributes.IDENTITY, identity)
        }
    }
}
