package com.whiteboard2.app.notebooklm

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

const val NOTEBOOKLM_AUTH_PREFS_NAME = "wb2_notebooklm_auth"
private const val OAUTH_TOKEN_URL = "https://oauth2.googleapis.com/token"
private const val EXPIRY_SKEW_MS = 60_000L

data class NotebookLmAuthConfig(
    val projectId: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val refreshToken: String = "",
    val accessToken: String = "",
    val expiresAtMs: Long = 0L,
) {
    val isConfigured: Boolean
        get() = projectId.isNotBlank() &&
            clientId.isNotBlank() &&
            clientSecret.isNotBlank() &&
            refreshToken.isNotBlank()
}

@Serializable
private data class AdcCredentialsJson(
    @SerialName("client_id")
    val clientId: String,
    @SerialName("client_secret")
    val clientSecret: String,
    @SerialName("refresh_token")
    val refreshToken: String,
    @SerialName("quota_project_id")
    val quotaProjectId: String? = null,
)

@Serializable
private data class OAuthTokenResponse(
    @SerialName("access_token")
    val accessToken: String,
    @SerialName("expires_in")
    val expiresIn: Long,
)

/**
 * Private SharedPreferences credential store for NotebookLM GCP OAuth (`wb2_notebooklm_auth`).
 * Never persists tokens inside `whiteboard.db`.
 */
class NotebookLmAuthStore(
    private val prefs: SharedPreferences,
    private val tokenUrl: String = OAUTH_TOKEN_URL,
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(NOTEBOOKLM_AUTH_PREFS_NAME, Context.MODE_PRIVATE),
    )

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }

    fun load(): NotebookLmAuthConfig = synchronized(lock) {
        NotebookLmAuthConfig(
            projectId = prefs.getString(KEY_PROJECT_ID, "")!!,
            clientId = prefs.getString(KEY_CLIENT_ID, "")!!,
            clientSecret = prefs.getString(KEY_CLIENT_SECRET, "")!!,
            refreshToken = prefs.getString(KEY_REFRESH_TOKEN, "")!!,
            accessToken = prefs.getString(KEY_ACCESS_TOKEN, "")!!,
            expiresAtMs = prefs.getLong(KEY_EXPIRES_AT_MS, 0L),
        )
    }

    fun save(
        projectId: String,
        clientId: String,
        clientSecret: String,
        refreshToken: String,
    ): NotebookLmAuthConfig = synchronized(lock) {
        val cleanProject = projectId.trim()
        val cleanClientId = clientId.trim()
        val cleanClientSecret = clientSecret.trim()
        val cleanRefresh = refreshToken.trim()
        prefs.edit {
            putString(KEY_PROJECT_ID, cleanProject)
            putString(KEY_CLIENT_ID, cleanClientId)
            putString(KEY_CLIENT_SECRET, cleanClientSecret)
            putString(KEY_REFRESH_TOKEN, cleanRefresh)
            putString(KEY_ACCESS_TOKEN, "")
            putLong(KEY_EXPIRES_AT_MS, 0L)
        }
        load()
    }

    fun importAdcJson(rawJson: String): NotebookLmAuthConfig {
        val adc = json.decodeFromString(AdcCredentialsJson.serializer(), rawJson.trim())
        val existingProject = load().projectId
        val projectId = adc.quotaProjectId?.takeIf { it.isNotBlank() } ?: existingProject
        return save(
            projectId = projectId,
            clientId = adc.clientId,
            clientSecret = adc.clientSecret,
            refreshToken = adc.refreshToken,
        )
    }

    fun clear() = synchronized(lock) {
        prefs.edit { clear() }
    }

    fun getValidAccessToken(httpClient: OkHttpClient, nowMs: Long = System.currentTimeMillis()): Pair<String, String> {
        val config = synchronized(lock) {
            val current = load()
            check(current.isConfigured) {
                "NotebookLM credentials not configured. Open NotebookLM Settings to add OAuth credentials."
            }
            if (current.accessToken.isNotBlank() && current.expiresAtMs - EXPIRY_SKEW_MS > nowMs) {
                return current.accessToken to current.projectId
            }
            current
        }

        val body = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("client_id", config.clientId)
            .add("client_secret", config.clientSecret)
            .add("refresh_token", config.refreshToken)
            .build()

        val request = Request.Builder()
            .url(tokenUrl)
            .post(body)
            .build()

        val refreshed = httpClient.newCall(request).execute().use { response ->
            val responseText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IOException("OAuth token refresh failed (${response.code}): $responseText")
            }
            json.decodeFromString(OAuthTokenResponse.serializer(), responseText)
        }

        val expiresAt = nowMs + refreshed.expiresIn * 1000L
        synchronized(lock) {
            prefs.edit {
                putString(KEY_ACCESS_TOKEN, refreshed.accessToken)
                putLong(KEY_EXPIRES_AT_MS, expiresAt)
            }
        }
        return refreshed.accessToken to config.projectId
    }

    private companion object {
        const val KEY_PROJECT_ID = "project_id"
        const val KEY_CLIENT_ID = "client_id"
        const val KEY_CLIENT_SECRET = "client_secret"
        const val KEY_REFRESH_TOKEN = "refresh_token"
        const val KEY_ACCESS_TOKEN = "access_token"
        const val KEY_EXPIRES_AT_MS = "expires_at_ms"
    }
}
