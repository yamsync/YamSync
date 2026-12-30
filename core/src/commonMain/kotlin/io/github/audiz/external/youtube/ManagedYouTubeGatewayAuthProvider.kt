package io.github.audiz.external.youtube

interface ManagedYouTubeGatewayAuthProvider {
    fun isAvailable(): Boolean
    fun apiBaseUrl(): String
    fun deviceId(): String
    suspend fun getAccessToken(forceRefresh: Boolean = false): String?
    fun onAccessRejected(statusCode: Int, errorCode: String?)
}
