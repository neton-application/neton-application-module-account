package controller.app.account.dto

import kotlinx.serialization.Serializable

/**
 * 活跃会话台账的一行（一次「会话 ssn + IP」观测）。
 *
 * - [kind]：`login`=登录锚点行，`access`=登录后访问 IP 变化追加的行。
 * - [current]：该行所属会话就是发起本次请求的会话（前端打「当前」徽章）。
 * - [revoked]：该会话已被注销（同一 ssn 的所有行一起置位）。
 * - [region]：写入时按 IP 反查的归属地（国家 省 市），库未配置或私有地址为 null。
 */
@Serializable
data class AccountAccessSessionVO(
    val id: Long,
    val sessionId: String,
    val clientType: String,
    val ip: String?,
    val region: String?,
    val kind: String,
    val revoked: Boolean,
    val current: Boolean,
    val createdAt: Long,
    val lastSeenAt: Long,
)

/** 注销单个会话：按 ssn 精确吊销（该 ssn 的所有台账行一起标记）。 */
@Serializable
data class RevokeSessionRequest(
    val sessionId: String,
)

/** 批量注销：一次吊销多个 ssn，只处理属于本人的会话。 */
@Serializable
data class RevokeSessionsRequest(
    val sessionIds: List<String>,
)

@Serializable
data class RevokeSessionsResponse(
    val revoked: Int,
)