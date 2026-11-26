package io.github.aedev.flow.data.auth

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.aedev.flow.data.local.ChannelSubscription
import io.github.aedev.flow.data.local.SubscriptionRepository
import io.github.aedev.flow.data.local.safePreferencesDataStore
import io.github.aedev.flow.data.profile.StoreScope
import io.github.aedev.flow.innertube.YouTube
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

@EntryPoint
@InstallIn(SingletonComponent::class)
interface YouTubeAuthEntryPoint {
    fun youTubeAuthManager(): YouTubeAuthManager
}

fun getYouTubeAuthManager(context: Context): YouTubeAuthManager {
    return EntryPointAccessors.fromApplication(
        context.applicationContext,
        YouTubeAuthEntryPoint::class.java,
    ).youTubeAuthManager()
}

private val Context.googleAuthDataStore: DataStore<Preferences> by safePreferencesDataStore(
    name = "google_auth",
    scope = StoreScope.PROFILE_PRIVATE,
)

sealed interface GoogleAuthState {
    data object LoggedOut : GoogleAuthState
    data class CodePending(val userCode: String, val verificationUrl: String) : GoogleAuthState
    data class LoggedIn(val accountLabel: String = "Bağlı Google Hesabı") : GoogleAuthState
    data class Syncing(val message: String) : GoogleAuthState
    data class Error(val message: String) : GoogleAuthState
}

@Singleton
class YouTubeAuthManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val okHttpClient: OkHttpClient,
) {
    companion object {
        private const val TAG = "YouTubeAuthManager"
        private const val CLIENT_ID = "861556708454-d6dlm3lh05idd8npek18k6be8ba3oc68.apps.googleusercontent.com"
        private const val CLIENT_SECRET = "SboVhoG9s0rNafixCSGGKXAT"
        private const val SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content"

        private val KEY_ACCESS_TOKEN = stringPreferencesKey("google_access_token")
        private val KEY_REFRESH_TOKEN = stringPreferencesKey("google_refresh_token")
        private val KEY_USER_EMAIL = stringPreferencesKey("google_user_email")
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _authState = MutableStateFlow<GoogleAuthState>(GoogleAuthState.LoggedOut)
    val authState: StateFlow<GoogleAuthState> = _authState.asStateFlow()

    private var activeDeviceCode: String? = null
    private var isPolling = false

    init {
        scope.launch {
            loadSavedSession()
        }
    }

    suspend fun loadSavedSession() = withContext(Dispatchers.IO) {
        try {
            val prefs = context.googleAuthDataStore.data.first()
            val accessToken = prefs[KEY_ACCESS_TOKEN]
            val refreshToken = prefs[KEY_REFRESH_TOKEN]
            val email = prefs[KEY_USER_EMAIL] ?: "Bağlı Google Hesabı"

            if (!accessToken.isNullOrBlank()) {
                YouTube.accessToken = accessToken
                _authState.value = GoogleAuthState.LoggedIn(email)
            } else if (!refreshToken.isNullOrBlank()) {
                refreshAccessToken(refreshToken)
            } else {
                _authState.value = GoogleAuthState.LoggedOut
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading saved auth session", e)
            _authState.value = GoogleAuthState.LoggedOut
        }
    }

    fun startLogin() {
        if (isPolling) return
        scope.launch {
            try {
                _authState.value = GoogleAuthState.Syncing("Giriş kodu alınıyor...")
                val formBody = FormBody.Builder()
                    .add("client_id", CLIENT_ID)
                    .add("scope", SCOPE)
                    .build()

                val request = Request.Builder()
                    .url("https://oauth2.googleapis.com/device/code")
                    .post(formBody)
                    .build()

                val response = okHttpClient.newCall(request).execute()
                val bodyStr = response.body?.string() ?: throw IllegalStateException("Boş yanıt alındı")

                val json = JSONObject(bodyStr)
                if (json.has("device_code") && json.has("user_code")) {
                    val deviceCode = json.getString("device_code")
                    val userCode = json.getString("user_code")
                    val verificationUrl = json.optString("verification_url", "https://www.google.com/device")
                    val interval = json.optInt("interval", 5).coerceAtLeast(5)

                    activeDeviceCode = deviceCode
                    _authState.value = GoogleAuthState.CodePending(userCode, verificationUrl)
                    pollForToken(deviceCode, interval)
                } else {
                    val err = json.optString("error_description", "Cihaz kodu alınamadı")
                    _authState.value = GoogleAuthState.Error(err)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Device code request failed", e)
                _authState.value = GoogleAuthState.Error(e.message ?: "Bağlantı hatası")
            }
        }
    }

    fun cancelLogin() {
        isPolling = false
        activeDeviceCode = null
        if (_authState.value is GoogleAuthState.CodePending) {
            _authState.value = GoogleAuthState.LoggedOut
        }
    }

    private fun pollForToken(deviceCode: String, intervalSeconds: Int) {
        isPolling = true
        scope.launch {
            val intervalMs = intervalSeconds * 1000L
            while (isPolling && activeDeviceCode == deviceCode) {
                delay(intervalMs)
                if (!isPolling) break

                try {
                    val formBody = FormBody.Builder()
                        .add("client_id", CLIENT_ID)
                        .add("client_secret", CLIENT_SECRET)
                        .add("code", deviceCode)
                        .add("grant_type", "http://oauth.net/grant_type/device/1.0")
                        .build()

                    val request = Request.Builder()
                        .url("https://oauth2.googleapis.com/token")
                        .post(formBody)
                        .build()

                    val response = okHttpClient.newCall(request).execute()
                    val bodyStr = response.body?.string() ?: continue
                    val json = JSONObject(bodyStr)

                    if (json.has("access_token")) {
                        val accessToken = json.getString("access_token")
                        val refreshToken = json.optString("refresh_token", "")
                        isPolling = false
                        activeDeviceCode = null

                        saveTokens(accessToken, refreshToken)
                        YouTube.accessToken = accessToken
                        _authState.value = GoogleAuthState.LoggedIn("Bağlı Google Hesabı")

                        // Oturum açılır açılmaz abonelikleri senkronize et
                        syncSubscriptions()
                        break
                    } else {
                        val error = json.optString("error")
                        when (error) {
                            "authorization_pending" -> continue
                            "slow_down" -> delay(5000L)
                            else -> {
                                isPolling = false
                                _authState.value = GoogleAuthState.Error(json.optString("error_description", error))
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Token polling error", e)
                }
            }
        }
    }

    suspend fun refreshAccessToken(refreshToken: String) = withContext(Dispatchers.IO) {
        try {
            val formBody = FormBody.Builder()
                .add("client_id", CLIENT_ID)
                .add("client_secret", CLIENT_SECRET)
                .add("refresh_token", refreshToken)
                .add("grant_type", "refresh_token")
                .build()

            val request = Request.Builder()
                .url("https://oauth2.googleapis.com/token")
                .post(formBody)
                .build()

            val response = okHttpClient.newCall(request).execute()
            val bodyStr = response.body?.string() ?: return@withContext
            val json = JSONObject(bodyStr)

            if (json.has("access_token")) {
                val newAccessToken = json.getString("access_token")
                saveTokens(newAccessToken, refreshToken)
                YouTube.accessToken = newAccessToken
                _authState.value = GoogleAuthState.LoggedIn("Bağlı Google Hesabı")
            } else {
                logout()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Refresh token failed", e)
        }
    }

    private suspend fun saveTokens(accessToken: String, refreshToken: String) {
        context.googleAuthDataStore.edit { prefs ->
            prefs[KEY_ACCESS_TOKEN] = accessToken
            if (refreshToken.isNotBlank()) {
                prefs[KEY_REFRESH_TOKEN] = refreshToken
            }
        }
    }

    fun logout() {
        isPolling = false
        activeDeviceCode = null
        YouTube.accessToken = null
        scope.launch {
            context.googleAuthDataStore.edit { prefs ->
                prefs.remove(KEY_ACCESS_TOKEN)
                prefs.remove(KEY_REFRESH_TOKEN)
                prefs.remove(KEY_USER_EMAIL)
            }
            _authState.value = GoogleAuthState.LoggedOut
        }
    }

    fun syncSubscriptions() {
        scope.launch {
            val token = YouTube.accessToken ?: return@launch
            _authState.value = GoogleAuthState.Syncing("Abonelikler YouTube hesabından alınıyor...")
            try {
                val subRepo = SubscriptionRepository.getInstance(context)
                val channels = fetchSubscribedChannels(token)
                for (ch in channels) {
                    subRepo.subscribe(ch)
                }
                _authState.value = GoogleAuthState.LoggedIn("Bağlı (${channels.size} abone senkronize edildi)")
            } catch (e: Exception) {
                Log.e(TAG, "Sync subscriptions failed", e)
                _authState.value = GoogleAuthState.LoggedIn("Bağlı (Senkronizasyon hatası: ${e.message})")
            }
        }
    }

    private fun fetchSubscribedChannels(accessToken: String): List<ChannelSubscription> {
        val result = mutableListOf<ChannelSubscription>()
        try {
            val bodyJson = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "TVHTML5")
                        put("clientVersion", "7.20260213.00.00")
                    })
                })
                put("browseId", "FEsubscriptions")
            }

            val request = Request.Builder()
                .url("https://www.youtube.com/youtubei/v1/browse")
                .header("Authorization", "Bearer $accessToken")
                .header("X-YouTube-Client-Name", "7")
                .header("X-YouTube-Client-Version", "7.20260213.00.00")
                .header("X-Origin", "https://www.youtube.com")
                .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val response = okHttpClient.newCall(request).execute()
            val respStr = response.body?.string() ?: return emptyList()

            // Yanıt içerisindeki kanalları ayrıştır
            parseChannelsFromJson(respStr, result)
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching subscribed channels", e)
        }
        return result
    }

    private fun parseChannelsFromJson(jsonStr: String, outList: MutableList<ChannelSubscription>) {
        try {
            val root = JSONObject(jsonStr)
            val jsonArrayStr = root.toString()
            // Regex ile kanal ID ve isimlerini güvenle topla
            val ucRegex = Regex("\"browseId\"\\s*:\\s*\"(UC[a-zA-Z0-9_-]{22})\"")
            val titleRegex = Regex("\"title\"\\s*:\\s*\\{\\s*\"runs\"\\s*:\\s*\\[\\s*\\{\\s*\"text\"\\s*:\\s*\"([^\"]+)\"")
            val matches = ucRegex.findAll(jsonArrayStr).toList()
            val titles = titleRegex.findAll(jsonArrayStr).map { it.groupValues[1] }.toList()

            val seen = mutableSetOf<String>()
            for (i in matches.indices) {
                val channelId = matches[i].groupValues[1]
                if (seen.add(channelId)) {
                    val name = titles.getOrNull(i) ?: "YouTube Kanalı"
                    outList.add(
                        ChannelSubscription(
                            channelId = channelId,
                            channelName = name,
                            channelThumbnail = "",
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "JSON parse error", e)
        }
    }
}
