package controller.app.account

import controller.app.account.dto.AccountAccessSessionVO
import controller.app.account.dto.RevokeSessionRequest
import controller.app.account.dto.RevokeSessionsRequest
import controller.app.account.dto.RevokeSessionsResponse
import dto.PageResponse
import logic.AccountAccessSessionLogic
import logic.AccountErrorCodes
import neton.core.annotations.Body
import neton.core.annotations.Controller
import neton.core.annotations.Get
import neton.core.annotations.Post
import neton.core.annotations.Query
import neton.core.annotations.RateLimit
import neton.core.annotations.RateLimitScope
import neton.core.interfaces.Identity
import security.RealmIdentity

/**
 * 当前登录用户的活跃会话台账（`/app/account/sessions/…`，console「活跃会话管理」）。
 *
 * 用户 id 只取自会话，不接受请求参数，所以只能看 / 注销自己的会话。注销按 ssn 精确吊销
 * （复用 system 的 SessionRevocation），归属校验在 [AccountAccessSessionLogic.revoke] 内完成。
 */
@Controller("/account/sessions")
class AccountAccessSessionController(
    private val sessions: AccountAccessSessionLogic,
) {
    @Get("/page")
    suspend fun page(
        identity: Identity,
        @Query pageNo: Int = 1,
        @Query pageSize: Int = 20,
    ): PageResponse<AccountAccessSessionVO> =
        sessions.page(identity.id.toLong(), pageNo, pageSize, (identity as? RealmIdentity)?.sessionId)

    @Post("/revoke")
    @RateLimit(windowSeconds = 60, maxRequests = 30, scope = RateLimitScope.USER, message = AccountErrorCodes.ATTEMPTS_RATE_LIMITED)
    suspend fun revoke(identity: Identity, @Body request: RevokeSessionRequest): RevokeSessionsResponse =
        RevokeSessionsResponse(sessions.revoke(identity.id.toLong(), listOf(request.sessionId)))

    @Post("/revoke-batch")
    @RateLimit(windowSeconds = 60, maxRequests = 30, scope = RateLimitScope.USER, message = AccountErrorCodes.ATTEMPTS_RATE_LIMITED)
    suspend fun revokeBatch(identity: Identity, @Body request: RevokeSessionsRequest): RevokeSessionsResponse =
        RevokeSessionsResponse(sessions.revoke(identity.id.toLong(), request.sessionIds))
}