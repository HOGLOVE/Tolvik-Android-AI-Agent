package com.mobileagent.data.github

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** GET /user 的响应（只取展示需要的字段，缺字段容错）。 */
@Serializable
data class GitHubUserResponse(
    val login: String = "",
    val name: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null
)

/** POST /login/device/code 的响应；失败时 [error]/[errorDescription] 非空。 */
@Serializable
data class DeviceCodeResponse(
    @SerialName("device_code") val deviceCode: String = "",
    @SerialName("user_code") val userCode: String = "",
    @SerialName("verification_uri") val verificationUri: String = "",
    /** 带 user_code 预填的地址；GitHub 不一定返回，缺省空串时退回 [verificationUri]。 */
    @SerialName("verification_uri_complete") val verificationUriComplete: String = "",
    @SerialName("expires_in") val expiresIn: Int = 900,
    val interval: Int = 5,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null
)

/** POST /login/oauth/access_token 的响应：成功给 access_token，否则给 error。 */
@Serializable
data class TokenResponse(
    @SerialName("access_token") val accessToken: String = "",
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
    /** slow_down 时服务端可能给出的建议间隔（秒）。 */
    val interval: Int? = null
)

/** 登录成功后保存/展示的账号信息。 */
data class GitHubAccount(
    val login: String,
    val name: String,
    val avatarUrl: String
)

/** 设备码流程进行中要展示给用户的信息。 */
data class DeviceFlowPrompt(
    val userCode: String,
    val verificationUri: String,
    /** 带 code 预填的地址，为空时界面退回 [verificationUri]。 */
    val verificationUriComplete: String = ""
) {
    /** 实际要打开的地址：优先用预填好的完整链接，省掉手输验证码。 */
    val bestUri: String get() = verificationUriComplete.ifBlank { verificationUri }
}
