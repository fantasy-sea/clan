package com.fantaysea.clan.data.remote

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path

interface ClanApi {
    @POST("api/v1/devices/register")
    suspend fun registerDevice(@Body request: RegisterDeviceRequest): Response<ApiEnvelope<RegisterDeviceResponse>>

    @GET("api/v1/devices/me")
    suspend fun getCurrentDevice(@Header("Authorization") authorization: String): Response<ApiEnvelope<DeviceResponse>>

    /**
     * 修改已配对设备(绑定关系上对方设备)的名称。
     * 服务端 `PATCH /api/v1/bindings/{deviceId}` 会校验调用方与目标设备已绑定,
     * 更新目标设备的 deviceName 并返回最新绑定。
     */
    @PATCH("api/v1/bindings/{deviceId}")
    suspend fun renameBinding(
        @Header("Authorization") authorization: String,
        @Path("deviceId") deviceId: String,
        @Body request: RenameDeviceRequest,
    ): Response<ApiEnvelope<BindingResponse>>

    @GET("api/v1/bindings")
    suspend fun listBindings(@Header("Authorization") authorization: String): Response<ApiEnvelope<List<BindingResponse>>>

    @GET("api/v1/bindings/{deviceId}")
    suspend fun getBinding(
        @Header("Authorization") authorization: String,
        @Path("deviceId") deviceId: String,
    ): Response<ApiEnvelope<BindingResponse>>

    @DELETE("api/v1/bindings/{deviceId}")
    suspend fun deleteBinding(
        @Header("Authorization") authorization: String,
        @Path("deviceId") deviceId: String,
    ): Response<ApiEnvelope<JsonElement>>

    @POST("api/v1/pairing/codes")
    suspend fun createPairingCode(
        @Header("Authorization") authorization: String,
    ): Response<ApiEnvelope<PairingCodeResponse>>

    @POST("api/v1/pairing/verify")
    suspend fun verifyPairingCode(
        @Header("Authorization") authorization: String,
        @Body request: PairingVerifyRequest,
    ): Response<ApiEnvelope<PairingVerifyResponse>>

    @POST("api/v1/pairing/requests/{requestId}/accept")
    suspend fun acceptPairingRequest(
        @Header("Authorization") authorization: String,
        @Path("requestId") requestId: String,
    ): Response<ApiEnvelope<PairingRequestResponse>>

    @POST("api/v1/pairing/requests/{requestId}/reject")
    suspend fun rejectPairingRequest(
        @Header("Authorization") authorization: String,
        @Path("requestId") requestId: String,
    ): Response<ApiEnvelope<PairingRequestResponse>>

    @POST("api/v1/pairing/requests/{requestId}/cancel")
    suspend fun cancelPairingRequest(
        @Header("Authorization") authorization: String,
        @Path("requestId") requestId: String,
    ): Response<ApiEnvelope<PairingRequestResponse>>

    // ── P4：远程会话 ──────────────────────────────────────────

    @POST("api/v1/sessions")
    suspend fun createSession(
        @Header("Authorization") authorization: String,
        @Body request: CreateSessionRequest,
    ): Response<ApiEnvelope<SessionResponse>>

    @GET("api/v1/sessions/{sessionId}")
    suspend fun getSession(
        @Header("Authorization") authorization: String,
        @Path("sessionId") sessionId: String,
    ): Response<ApiEnvelope<SessionResponse>>

    @POST("api/v1/sessions/{sessionId}/accept")
    suspend fun acceptSession(
        @Header("Authorization") authorization: String,
        @Path("sessionId") sessionId: String,
    ): Response<ApiEnvelope<SessionResponse>>

    @POST("api/v1/sessions/{sessionId}/reject")
    suspend fun rejectSession(
        @Header("Authorization") authorization: String,
        @Path("sessionId") sessionId: String,
    ): Response<ApiEnvelope<SessionResponse>>

    @POST("api/v1/sessions/{sessionId}/end")
    suspend fun endSession(
        @Header("Authorization") authorization: String,
        @Path("sessionId") sessionId: String,
    ): Response<ApiEnvelope<SessionResponse>>
}

@Serializable
data class ApiEnvelope<T>(val code: Int, val message: String, val data: T? = null)

@Serializable
data class RegisterDeviceRequest(
    val deviceName: String,
    val platform: String,
    val model: String,
    val androidVersion: String,
    /** SHA-256(OAID) 的 64 位小写 hex；OAID 不可用时为 null。 */
    val oaidFingerprint: String? = null,
    /** SHA-256(ANDROID_ID) 的 64 位小写 hex。 */
    val androidIdFingerprint: String? = null,
    /** 旧服务端兼容字段，值与 [androidIdFingerprint] 相同；新版服务端会校验二者一致。 */
    val deviceFingerprint: String? = null,
)

@Serializable
data class RegisterDeviceResponse(val deviceId: String, val deviceToken: String)

/**
 * PATCH /api/v1/bindings/{deviceId} 请求。
 */
@Serializable
data class RenameDeviceRequest(
    val deviceName: String,
)

@Serializable
data class DeviceResponse(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val model: String? = null,
    val androidVersion: String? = null,
    val online: Boolean = false,
    val lastSeenAt: String? = null,
    val createdAt: String? = null,
)

/** 绑定列表/单条查询共用的响应；字段与后端 BindingResponse 对齐。 */
@Serializable
data class BindingResponse(
    val deviceId: String,
    val deviceName: String,
    val platform: String,
    val model: String? = null,
    val androidVersion: String? = null,
    val online: Boolean = false,
    val lastSeenAt: String? = null,
    val boundAt: String? = null,
    val createdAt: String? = null,
)

@Serializable
data class PairingCodeResponse(
    val pairingCode: String,
    val expiresAt: String,
)

@Serializable
data class PairingVerifyRequest(val pairingCode: String)

@Serializable
data class PairingVerifyResponse(
    val requestId: String,
    val expiresAt: String,
)

@Serializable
data class PairingRequestResponse(
    val requestId: String,
    val status: String,
    val expiresAt: String,
    val handledAt: String? = null,
)

@Serializable
data class CreateSessionRequest(val targetDeviceId: String)

/** 服务端会话内通话快照；用于 WS 丢帧时 REST 对账收敛。 */
@Serializable
data class SessionCallResponse(
    val callId: String,
    val status: String,
    val reason: String? = null,
)

/** 与后端 SessionResponse 对齐；时间字段为 UTC ISO-8601。 */
@Serializable
data class SessionResponse(
    val sessionId: String,
    val controllerDeviceId: String,
    val controlledDeviceId: String,
    val status: String,
    val expiresAt: String? = null,
    val createdAt: String? = null,
    val acceptedAt: String? = null,
    val connectExpiresAt: String? = null,
    val connectedAt: String? = null,
    val rejectedAt: String? = null,
    val endedAt: String? = null,
    val failedAt: String? = null,
    val failureReason: String? = null,
    val call: SessionCallResponse? = null,
)
