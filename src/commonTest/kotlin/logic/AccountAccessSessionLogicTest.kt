package logic

import security.SessionRevocation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * 活跃会话的纯策略单测（不碰 DB）：客户端类型推断 + ssn 合法性。每条都带反例，证明判定真的会区分，
 * 而不是恒真。真实落库 / 归属 / 注销在 [AccountAccessSessionDbTest] 用真 PostgreSQL 验收。
 */
class AccountAccessSessionLogicTest {

    @Test
    fun `client type prefers reported platform then falls back to user agent`() {
        // 自报 platform 优先（console=web、Android=android、iOS=ios、鸿蒙=harmony）。
        assertEquals("web", AccountAccessSessionLogic.clientTypeOf("web", null))
        assertEquals("android", AccountAccessSessionLogic.clientTypeOf("android", null))
        assertEquals("ios", AccountAccessSessionLogic.clientTypeOf("iOS", null))
        assertEquals("ios", AccountAccessSessionLogic.clientTypeOf("iPhone", null))
        assertEquals("ios", AccountAccessSessionLogic.clientTypeOf("iPad", null))
        assertEquals("harmony", AccountAccessSessionLogic.clientTypeOf("HarmonyOS", null))
        // 归一化：去空白 + 小写。
        assertEquals("web", AccountAccessSessionLogic.clientTypeOf("  WEB  ", null))
        // platform 优先于 UA：自报 android 时即使 UA 像 iPhone 也按 android。
        assertEquals("android", AccountAccessSessionLogic.clientTypeOf("android", "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0)"))

        // 缺 platform → UA 兜底。
        assertEquals("android", AccountAccessSessionLogic.clientTypeOf(null, "Mozilla/5.0 (Linux; Android 13; SM-S901U)"))
        assertEquals("ios", AccountAccessSessionLogic.clientTypeOf(null, "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X)"))
        assertEquals("web", AccountAccessSessionLogic.clientTypeOf(null, "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)"))
        // 都没有 → unknown（空串也算没有）。
        assertEquals("unknown", AccountAccessSessionLogic.clientTypeOf(null, null))
        assertEquals("unknown", AccountAccessSessionLogic.clientTypeOf(null, ""))
        assertEquals("unknown", AccountAccessSessionLogic.clientTypeOf("   ", null))

        // 未知 platform 原样保留（截断到 32），不被误判成 web/unknown。
        assertEquals("customclient", AccountAccessSessionLogic.clientTypeOf("customclient", null))
        assertEquals(32, AccountAccessSessionLogic.clientTypeOf("x".repeat(80), null).length)

        // 反例：判定确实会区分，不是恒返回同一个值。
        assertNotEquals("android", AccountAccessSessionLogic.clientTypeOf("web", null))
        assertNotEquals("unknown", AccountAccessSessionLogic.clientTypeOf(null, "Mozilla/5.0 (Linux; Android 13)"))
    }

    @Test
    fun `session id validation accepts only 32 lowercase hex and rejects everything else`() {
        // 正例：真实生成器产物 + 一个已知的 32 位小写 hex。
        assertTrue(AccountAccessSessionLogic.isSessionId(SessionRevocation.newId()))
        assertTrue(AccountAccessSessionLogic.isSessionId("0123456789abcdef0123456789abcdef"))

        // 反例：长度不对、大写、非 hex、空、注入串一律拒绝。
        assertFalse(AccountAccessSessionLogic.isSessionId(""))
        assertFalse(AccountAccessSessionLogic.isSessionId("0123456789abcdef0123456789abcde"))   // 31
        assertFalse(AccountAccessSessionLogic.isSessionId("0123456789abcdef0123456789abcdef0")) // 33
        assertFalse(AccountAccessSessionLogic.isSessionId("0123456789ABCDEF0123456789ABCDEF"))   // 大写
        assertFalse(AccountAccessSessionLogic.isSessionId("0123456789abcdef0123456789abcdeg"))   // g 非 hex
        assertFalse(AccountAccessSessionLogic.isSessionId("not-a-session-id"))
        assertFalse(AccountAccessSessionLogic.isSessionId("'; DROP TABLE account_access_sessions;--"))
        // 32 位但含空格 / 连字符也拒绝。
        assertFalse(AccountAccessSessionLogic.isSessionId("0123456789abcdef-123456789abcdef"))
    }
}