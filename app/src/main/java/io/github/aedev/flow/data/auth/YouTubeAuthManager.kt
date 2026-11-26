package io.github.aedev.flow.data.auth

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.aedev.flow.data.engagement.FeedInvalidationBus
import io.github.aedev.flow.data.local.AppDatabase
import io.github.aedev.flow.data.local.ChannelSubscription
import io.github.aedev.flow.data.local.HomeFeedCacheRepository
import io.github.aedev.flow.data.local.LikedVideoInfo
import io.github.aedev.flow.data.local.LikedVideosRepository
import io.github.aedev.flow.data.local.SubscriptionRepository
import io.github.aedev.flow.data.local.entity.WatchHistoryEntity
import io.github.aedev.flow.data.local.safePreferencesDataStore
import io.github.aedev.flow.data.model.Video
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
import javax.inject.Inject
import javax.inject.Singleton

@dagger.hilt.EntryPoint
@dagger.hilt.InstallIn(dagger.hilt.components.SingletonComponent::class)
interface YouTubeAuthEntryPoint {
    fun youTubeAuthManager(): YouTubeAuthManager
}

fun getYouTubeAuthManager(context: Context): YouTubeAuthManager {
    val entryPoint = dagger.hilt.android.EntryPointAccessors.fromApplication(
        context.applicationContext,
        YouTubeAuthEntryPoint::class.java,
    )
    return entryPoint.youTubeAuthManager()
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
        private val KEY_EXPIRES_AT = longPreferencesKey("google_expires_at")
        private val KEY_LAST_SYNC_STATS = stringPreferencesKey("google_last_sync_stats")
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
            val lastStats = prefs[KEY_LAST_SYNC_STATS]
            val expiresAt = prefs[KEY_EXPIRES_AT] ?: 0L

            val displayLabel = if (!lastStats.isNullOrBlank()) "$email • $lastStats" else email

            if (!accessToken.isNullOrBlank()) {
                YouTube.accessToken = accessToken
                _authState.value = GoogleAuthState.LoggedIn(displayLabel)

                // Süresi dolmak üzereyse arka planda yenile
                if (expiresAt > 0 && System.currentTimeMillis() > expiresAt - 300_000L && !refreshToken.isNullOrBlank()) {
                    launch { refreshAccessToken(refreshToken, silent = true) }
                }
            } else if (!refreshToken.isNullOrBlank()) {
                refreshAccessToken(refreshToken, silent = false)
            } else {
                _authState.value = GoogleAuthState.LoggedOut
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error loading saved auth session", e)
            // Ağ veya okuma hatası durumunda oturumu kapatma, geçici durum bırak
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
                        val expiresIn = json.optLong("expires_in", 3600L)
                        isPolling = false
                        activeDeviceCode = null

                        val expiresAt = System.currentTimeMillis() + (expiresIn * 1000L)
                        saveTokens(accessToken, refreshToken, expiresAt)
                        YouTube.accessToken = accessToken

                        // Kullanıcı adını veya e-postasını çekmeyi dene
                        val email = fetchUserInfo(accessToken) ?: "Bağlı Google Hesabı"
                        saveUserEmail(email)

                        _authState.value = GoogleAuthState.LoggedIn(email)

                        // Oturum açılır açılmaz tam senkronizasyonu başlat
                        syncAll()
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

    suspend fun refreshAccessToken(refreshToken: String, silent: Boolean = false) = withContext(Dispatchers.IO) {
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
                val expiresIn = json.optLong("expires_in", 3600L)
                val expiresAt = System.currentTimeMillis() + (expiresIn * 1000L)
                saveTokens(newAccessToken, refreshToken, expiresAt)
                YouTube.accessToken = newAccessToken

                val prefs = context.googleAuthDataStore.data.first()
                val email = prefs[KEY_USER_EMAIL] ?: "Bağlı Google Hesabı"
                val stats = prefs[KEY_LAST_SYNC_STATS]
                val label = if (!stats.isNullOrBlank()) "$email • $stats" else email
                _authState.value = GoogleAuthState.LoggedIn(label)
            } else {
                val error = json.optString("error")
                // Yalnızca kullanıcı yetkiyi iptal etmişse (invalid_grant) oturumu sil
                if (error == "invalid_grant") {
                    logout()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Refresh token failed due to network", e)
            // Ağ hatasında oturumu ASLA silme
        }
    }

    private suspend fun saveTokens(accessToken: String, refreshToken: String, expiresAt: Long) {
        context.googleAuthDataStore.edit { prefs ->
            prefs[KEY_ACCESS_TOKEN] = accessToken
            if (refreshToken.isNotBlank()) {
                prefs[KEY_REFRESH_TOKEN] = refreshToken
            }
            if (expiresAt > 0) {
                prefs[KEY_EXPIRES_AT] = expiresAt
            }
        }
    }

    private suspend fun saveUserEmail(email: String) {
        context.googleAuthDataStore.edit { prefs ->
            prefs[KEY_USER_EMAIL] = email
        }
    }

    private suspend fun saveSyncStats(stats: String) {
        context.googleAuthDataStore.edit { prefs ->
            prefs[KEY_LAST_SYNC_STATS] = stats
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
                prefs.remove(KEY_EXPIRES_AT)
                prefs.remove(KEY_LAST_SYNC_STATS)
            }
            _authState.value = GoogleAuthState.LoggedOut
        }
    }

    fun syncSubscriptions() {
        syncAll()
    }

    /**
     * Tam YouTube Client Senkronizasyonu:
     * 1. Abonelikler (Kanallar ve yeni videolar)
     * 2. Beğenilen Videolar ve Müzikler (Liked Videos / Liked Music)
     * 3. İzleme Geçmişi (Watch History)
     * 4. Kişiselleştirilmiş Ana Sayfa Önerileri (Home Recommendations)
     */
    fun syncAll() {
        scope.launch {
            val token = YouTube.accessToken ?: run {
                val prefs = context.googleAuthDataStore.data.first()
                val savedToken = prefs[KEY_ACCESS_TOKEN]
                if (savedToken.isNullOrBlank()) return@launch
                YouTube.accessToken = savedToken
                savedToken
            }

            val prefs = context.googleAuthDataStore.data.first()
            val email = prefs[KEY_USER_EMAIL] ?: "Bağlı Google Hesabı"

            try {
                // 1. Abonelikleri Senkronize Et
                _authState.value = GoogleAuthState.Syncing("Abonelikler YouTube hesabından alınıyor...")
                val subRepo = SubscriptionRepository.getInstance(context)
                val channels = fetchSubscribedChannels(token)
                if (channels.isNotEmpty()) {
                    subRepo.subscribeAll(channels)
                }

                // 2. Beğenilen Videoları ve Müzikleri Al
                _authState.value = GoogleAuthState.Syncing("Beğenilen videolar ve müzikler alınıyor...")
                val likedRepo = LikedVideosRepository.getInstance(context)
                val likedVideos = fetchLikedVideos(token)
                if (likedVideos.isNotEmpty()) {
                    likedRepo.importLikes(likedVideos)
                }

                // 3. İzleme Geçmişini Senkronize Et
                _authState.value = GoogleAuthState.Syncing("İzleme geçmişi senkronize ediliyor...")
                val historyEntities = fetchWatchHistory(token)
                if (historyEntities.isNotEmpty()) {
                    AppDatabase.profile(context).watchHistoryDao().upsertAll(historyEntities)
                }

                // 4. Kişiselleştirilmiş Ana Sayfa Önerilerini Al
                _authState.value = GoogleAuthState.Syncing("Kişiselleştirilmiş öneriler güncelleniyor...")
                val recommendedVideos = fetchHomeRecommendations(token)
                if (recommendedVideos.isNotEmpty()) {
                    HomeFeedCacheRepository(context).saveLastFeed(recommendedVideos)
                }

                val statsSummary = "${channels.size} Abone • ${likedVideos.size} Beğeni • ${historyEntities.size} Geçmiş"
                saveSyncStats(statsSummary)

                _authState.value = GoogleAuthState.LoggedIn("$email • $statsSummary")
                Log.i(TAG, "Full Google Sync completed successfully: $statsSummary")
            } catch (e: Exception) {
                Log.e(TAG, "Sync all failed", e)
                _authState.value = GoogleAuthState.LoggedIn("$email (Senkronizasyon hatası: ${e.message})")
            }
        }
    }

    private fun fetchUserInfo(token: String): String? {
        return try {
            val request = Request.Builder()
                .url("https://www.googleapis.com/oauth2/v3/userinfo")
                .header("Authorization", "Bearer $token")
                .get()
                .build()
            val response = okHttpClient.newCall(request).execute()
            val body = response.body?.string() ?: return null
            val json = JSONObject(body)
            val email = json.optString("email")
            val name = json.optString("name")
            if (email.isNotBlank()) email else if (name.isNotBlank()) name else null
        } catch (e: Exception) {
            null
        }
    }

    private fun fetchSubscribedChannels(token: String): List<ChannelSubscription> {
        val result = mutableMapOf<String, ChannelSubscription>()
        try {
            // Önce FEchannels dene (Kanal Listesi)
            val bodyChannels = createBrowseBody("FEchannels")
            executeBrowseRequest(token, bodyChannels)?.let { jsonStr ->
                extractChannelsFromJson(JSONObject(jsonStr), result)
            }

            // Gerekirse FEsubscriptions da tara
            if (result.size < 5) {
                val bodySubs = createBrowseBody("FEsubscriptions")
                executeBrowseRequest(token, bodySubs)?.let { jsonStr ->
                    extractChannelsFromJson(JSONObject(jsonStr), result)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching channels", e)
        }
        val channels = result.values.toMutableList()
        // Herhangi bir kanalın logosu boşsa InnerTube üzerinden çek
        try {
            kotlinx.coroutines.runBlocking {
                for (i in channels.indices) {
                    val sub = channels[i]
                    if (sub.channelThumbnail.isBlank()) {
                        val avatar = runCatching {
                            YouTube.channelLanding(sub.channelId).getOrNull()?.header?.avatarUrl
                        }.getOrNull().orEmpty()
                        if (avatar.isNotBlank()) {
                            channels[i] = sub.copy(channelThumbnail = avatar)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error resolving avatars for channels: ${e.message}")
        }
        return channels
    }

    private fun fetchLikedVideos(token: String): List<LikedVideoInfo> {
        val result = mutableListOf<LikedVideoInfo>()
        try {
            // Beğenilen videolar listesi (VLLL)
            val bodyLikes = createBrowseBody("VLLL")
            executeBrowseRequest(token, bodyLikes)?.let { jsonStr ->
                extractVideosFromJson(JSONObject(jsonStr), result, isMusic = false)
            }

            // Beğenilen şarkılar (VLLM)
            val bodyMusicLikes = createBrowseBody("VLLM")
            executeBrowseRequest(token, bodyMusicLikes)?.let { jsonStr ->
                extractVideosFromJson(JSONObject(jsonStr), result, isMusic = true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching liked videos", e)
        }
        return result.distinctBy { it.videoId }
    }

    private fun fetchWatchHistory(token: String): List<WatchHistoryEntity> {
        val result = mutableListOf<WatchHistoryEntity>()
        try {
            val body = createBrowseBody("FEhistory")
            executeBrowseRequest(token, body)?.let { jsonStr ->
                extractHistoryFromJson(JSONObject(jsonStr), result)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching watch history", e)
        }
        return result.distinctBy { it.videoId }
    }

    private fun fetchHomeRecommendations(token: String): List<Video> {
        val result = mutableListOf<Video>()
        try {
            val body = createBrowseBody("FEwhat_to_watch")
            executeBrowseRequest(token, body)?.let { jsonStr ->
                extractHomeVideosFromJson(JSONObject(jsonStr), result)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching home recommendations", e)
        }
        return result.distinctBy { it.id }
    }

    private fun createBrowseBody(browseId: String): String {
        return JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", "TVHTML5")
                    put("clientVersion", "7.20260213.00.00")
                })
            })
            put("browseId", browseId)
        }.toString()
    }

    private fun executeBrowseRequest(token: String, bodyJson: String): String? {
        val request = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/browse")
            .header("Authorization", "Bearer $token")
            .header("X-YouTube-Client-Name", "7")
            .header("X-YouTube-Client-Version", "7.20260213.00.00")
            .header("X-Origin", "https://www.youtube.com")
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()

        val response = okHttpClient.newCall(request).execute()
        return response.body?.string()
    }

    // --- RECURSIVE JSON PARSERS ---

    private fun extractChannelsFromJson(root: Any, out: MutableMap<String, ChannelSubscription>) {
        when (root) {
            is JSONObject -> {
                // Kanal rendereri kontrolü
                val channelId = root.optString("browseId").takeIf { it.startsWith("UC") && it.length == 24 }
                    ?: root.optString("channelId").takeIf { it.startsWith("UC") && it.length == 24 }

                if (channelId != null) {
                    val title = extractText(root.opt("title"))
                        ?: extractText(root.opt("subscriberCountText"))
                    val thumbnail = extractThumbnail(root.opt("thumbnail"))
                        .ifEmpty { extractThumbnail(root.opt("avatar")) }
                        .ifEmpty { extractThumbnail(root.optJSONObject("thumbnailRenderer")) }
                        .ifEmpty { extractThumbnail(root.optJSONObject("avatarRenderer")) }
                        .ifEmpty { extractThumbnail(root.optJSONObject("channelThumbnailSupportedRenderers")) }

                    val existing = out[channelId]
                    if (existing == null) {
                        out[channelId] = ChannelSubscription(
                            channelId = channelId,
                            channelName = title ?: "YouTube Kanalı",
                            channelThumbnail = thumbnail,
                            subscribedAt = System.currentTimeMillis(),
                        )
                    } else {
                        val betterTitle = if ((existing.channelName == "YouTube Kanalı" || existing.channelName.isBlank()) && !title.isNullOrBlank()) title else existing.channelName
                        val betterThumbnail = if (existing.channelThumbnail.isBlank() && thumbnail.isNotBlank()) thumbnail else existing.channelThumbnail
                        if (betterTitle != existing.channelName || betterThumbnail != existing.channelThumbnail) {
                            out[channelId] = existing.copy(
                                channelName = betterTitle,
                                channelThumbnail = betterThumbnail,
                            )
                        }
                    }
                }

                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    extractChannelsFromJson(root.get(key), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until root.length()) {
                    extractChannelsFromJson(root.get(i), out)
                }
            }
        }
    }

    private fun extractVideosFromJson(root: Any, out: MutableList<LikedVideoInfo>, isMusic: Boolean) {
        when (root) {
            is JSONObject -> {
                val videoId = root.optString("videoId").takeIf { it.length == 11 }
                if (videoId != null) {
                    val title = extractText(root.opt("title")) ?: "Video"
                    val channelName = extractText(root.opt("shortBylineText"))
                        ?: extractText(root.opt("ownerText"))
                        ?: extractText(root.opt("author"))
                        ?: "Kanal"
                    val thumbnail = extractThumbnail(root.opt("thumbnail"))
                    val duration = root.optInt("lengthSeconds", 0)

                    out.add(
                        LikedVideoInfo(
                            videoId = videoId,
                            title = title,
                            thumbnail = thumbnail,
                            channelName = channelName,
                            likedAt = System.currentTimeMillis() - (out.size * 1000L),
                            isMusic = isMusic,
                            durationSeconds = duration,
                        )
                    )
                }

                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    extractVideosFromJson(root.get(key), out, isMusic)
                }
            }
            is JSONArray -> {
                for (i in 0 until root.length()) {
                    extractVideosFromJson(root.get(i), out, isMusic)
                }
            }
        }
    }

    private fun extractHistoryFromJson(root: Any, out: MutableList<WatchHistoryEntity>) {
        when (root) {
            is JSONObject -> {
                val videoId = root.optString("videoId").takeIf { it.length == 11 }
                if (videoId != null) {
                    val title = extractText(root.opt("title")) ?: "Video"
                    val channelName = extractText(root.opt("shortBylineText"))
                        ?: extractText(root.opt("ownerText"))
                        ?: "Kanal"
                    val thumbnail = extractThumbnail(root.opt("thumbnail"))
                    val duration = root.optLong("lengthSeconds", 0L) * 1000L

                    out.add(
                        WatchHistoryEntity(
                            videoId = videoId,
                            position = 0L,
                            duration = duration,
                            timestamp = System.currentTimeMillis() - (out.size * 60_000L),
                            title = title,
                            thumbnailUrl = thumbnail,
                            channelName = channelName,
                            channelId = "",
                            isMusic = false,
                            isShort = false,
                            isLocal = false,
                        )
                    )
                }

                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    extractHistoryFromJson(root.get(key), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until root.length()) {
                    extractHistoryFromJson(root.get(i), out)
                }
            }
        }
    }

    private fun extractHomeVideosFromJson(root: Any, out: MutableList<Video>) {
        when (root) {
            is JSONObject -> {
                val videoId = root.optString("videoId").takeIf { it.length == 11 }
                if (videoId != null) {
                    val title = extractText(root.opt("title")) ?: "Video"
                    val channelName = extractText(root.opt("shortBylineText"))
                        ?: extractText(root.opt("ownerText"))
                        ?: "Kanal"
                    val channelId = root.optString("channelId")
                    val thumbnail = extractThumbnail(root.opt("thumbnail"))
                    val duration = root.optInt("lengthSeconds", 0)

                    out.add(
                        Video(
                            id = videoId,
                            title = title,
                            channelName = channelName,
                            channelId = channelId,
                            thumbnailUrl = thumbnail,
                            duration = duration,
                            viewCount = 0L,
                            uploadDate = "",
                        )
                    )
                }

                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    extractHomeVideosFromJson(root.get(key), out)
                }
            }
            is JSONArray -> {
                for (i in 0 until root.length()) {
                    extractHomeVideosFromJson(root.get(i), out)
                }
            }
        }
    }

    private fun extractText(field: Any?): String? {
        if (field == null) return null
        if (field is String && field.isNotBlank()) return field
        if (field is JSONObject) {
            field.optString("simpleText").takeIf { it.isNotBlank() }?.let { return it }
            val runs = field.optJSONArray("runs")
            if (runs != null && runs.length() > 0) {
                val sb = StringBuilder()
                for (i in 0 until runs.length()) {
                    sb.append(runs.optJSONObject(i)?.optString("text").orEmpty())
                }
                if (sb.isNotBlank()) return sb.toString()
            }
        }
        return null
    }

    private fun extractThumbnail(field: Any?): String {
        if (field == null) return ""
        if (field is String && (field.startsWith("http://") || field.startsWith("https://") || field.startsWith("//"))) {
            return if (field.startsWith("//")) "https:$field" else field
        }
        if (field is JSONObject) {
            val urlDirect = field.optString("url")
            if (urlDirect.isNotBlank()) {
                return if (urlDirect.startsWith("//")) "https:$urlDirect" else urlDirect
            }
            val thumbnails = field.optJSONArray("thumbnails")
            if (thumbnails != null && thumbnails.length() > 0) {
                val best = thumbnails.optJSONObject(thumbnails.length() - 1)
                val url = best?.optString("url").orEmpty()
                if (url.startsWith("//")) return "https:$url"
                return url
            }
            val nested = field.optJSONObject("thumbnail") ?: field.optJSONObject("avatar")
            if (nested != null) {
                val res = extractThumbnail(nested)
                if (res.isNotBlank()) return res
            }
        }
        return ""
    }
}
