package br.com.songplus.companion.extras

import android.content.Context
import android.content.Intent
import android.net.Uri
import br.com.songplus.companion.adb.LocalAdbClient
import br.com.songplus.companion.adb.ShellResult
import br.com.songplus.companion.data.AppPrefs
import br.com.songplus.companion.overlay.FloatingOverlayManager
import br.com.songplus.companion.split.FreeformSplitManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

data class ExternalLaunchResult(
    val success: Boolean,
    val packageName: String,
    val launchMode: String,
    val message: String,
    val errorCode: String? = null,
    val videoId: String? = null,
    val title: String? = null
)

data class YouTubeTrackMatch(
    val videoId: String,
    val title: String? = null,
    val artist: String? = null
)

/**
 * Launches external navigation and media apps on BYD DiLink 3.0 (Android 10 / API 29):
 * - Waze (`com.waze`) via universal link `https://waze.com/ul?...` with fallback to `waze://?...` and ADB `am start`.
 * - YouTube ReVanced / RVX / Morphe (default) or YouTube Music when explicitly requested.
 *   Resolves the top matching `videoId` via InnerTube and opens via `ACTION_VIEW` (`watch?v=...`),
 *   falling back to `ACTION_VIEW` search results (`results?search_query=...`). This avoids
 *   `MEDIA_PLAY_FROM_SEARCH` and `ACTION_SEARCH`, whose `query` extra is dropped by YouTube's
 *   `GoodIntentions` sanitizer for third-party callers. Reuses the active `SplitAppOverlay`
 *   WebView when in `OVERLAY` mode so Waze stays visible underneath.
 */
class ExternalAppNavigator(
    private val context: Context,
    private val adb: LocalAdbClient,
    private val prefs: AppPrefs,
    private val splitManager: FreeformSplitManager? = null,
    private val overlayManager: FloatingOverlayManager? = null,
    private val httpClient: OkHttpClient = searchHttpClient
) {
    companion object {
        const val WAZE_PACKAGE = "com.waze"
        const val SPOTIFY_PACKAGE = "com.spotify.music"
        const val TOOL_WAZE_NAVIGATE = "waze_navigate"
        const val TOOL_YOUTUBE_SEARCH_MUSIC = "youtube_search_music"

        const val MODE_OPEN_HOME = "open_home"
        const val MODE_UNIVERSAL_LINK = "universal_link"
        const val MODE_SCHEME_URI = "scheme_uri"
        const val MODE_PLAY_VIDEO = "play_video"
        const val MODE_MEDIA_PLAY_FROM_SEARCH = "media_play_from_search"
        const val MODE_ACTION_SEARCH = "action_search"
        const val MODE_VIEW_RESULTS = "view_results"
        const val MODE_OVERLAY_WEB = "overlay_web"
        const val MODE_ADB_FALLBACK = "adb_fallback"

        private val VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val INNERTUBE_YOUTUBE_SEARCH_URL =
            "https://www.youtube.com/youtubei/v1/search?prettyPrint=false"
        private const val INNERTUBE_MUSIC_SEARCH_URL =
            "https://music.youtube.com/youtubei/v1/search?prettyPrint=false"
        private const val INNERTUBE_WEB_CLIENT_NAME = "WEB"
        private const val INNERTUBE_WEB_CLIENT_ID = "1"
        private const val INNERTUBE_WEB_CLIENT_VERSION = "2.20261201.01.00"
        private const val INNERTUBE_MUSIC_CLIENT_NAME = "WEB_REMIX"
        private const val INNERTUBE_MUSIC_CLIENT_ID = "67"
        private const val INNERTUBE_MUSIC_CLIENT_VERSION = "1.20261201.01.00"
        private const val INNERTUBE_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val SEARCH_CACHE_MAX_ENTRIES = 50
        private const val SEARCH_CACHE_TTL_MS = 5 * 60_000L

        private val searchHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(6, TimeUnit.SECONDS)
                .build()
        }

        private data class CachedTrackEntry(
            val match: YouTubeTrackMatch,
            val cachedAtMs: Long
        )

        private val searchCacheLock = Any()
        private val searchCache = object : LinkedHashMap<String, CachedTrackEntry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedTrackEntry>?): Boolean =
                size > SEARCH_CACHE_MAX_ENTRIES
        }

        internal var cacheClockMs: () -> Long = { System.currentTimeMillis() }

        fun clearSearchCache() {
            synchronized(searchCacheLock) { searchCache.clear() }
        }

        val YOUTUBE_CANDIDATES: List<String> = FreeformSplitManager.YOUTUBE_CANDIDATES

        val EXTRA_OPEN_SOURCE_YT_CANDIDATES: List<String> = listOf(
            "org.schabi.newpipe",
            "com.github.libretube"
        )

        val YOUTUBE_MUSIC_CANDIDATES: List<String> = listOf(
            "app.revanced.android.apps.youtube.music",
            "app.rvx.android.apps.youtube.music",
            "app.morphe.android.apps.youtube.music",
            "com.google.android.apps.youtube.music"
        )

        fun isYouTubeMusicPackage(pkg: String): Boolean {
            val lower = pkg.trim().lowercase(Locale.ROOT)
            return lower in YOUTUBE_MUSIC_CANDIDATES ||
                (lower.contains("youtube") && lower.contains("music"))
        }

        fun isYouTubeVideoPackage(pkg: String): Boolean {
            val lower = pkg.trim().lowercase(Locale.ROOT)
            return lower in YOUTUBE_CANDIDATES ||
                (lower.contains("youtube") && !lower.contains("music"))
        }

        fun isAnyYouTubePackage(pkg: String): Boolean =
            isYouTubeVideoPackage(pkg) || isYouTubeMusicPackage(pkg)

        fun encodeUriQueryParam(value: String): String =
            URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

        fun buildWazeUniversalUri(
            query: String? = null,
            latitude: Double? = null,
            longitude: Double? = null,
            navigate: Boolean = true
        ): String = buildWazeUri("https://waze.com/ul?", query, latitude, longitude, navigate)

        fun buildWazeSchemeUri(
            query: String? = null,
            latitude: Double? = null,
            longitude: Double? = null,
            navigate: Boolean = true
        ): String = buildWazeUri("waze://?", query, latitude, longitude, navigate)

        private fun buildWazeUri(
            prefix: String,
            query: String?,
            latitude: Double?,
            longitude: Double?,
            navigate: Boolean
        ): String {
            val params = mutableListOf<String>()
            val hasCoords = latitude != null && longitude != null
            if (hasCoords) {
                params.add(String.format(Locale.US, "ll=%.6f,%.6f", latitude, longitude))
            }
            val cleanQuery = query?.trim().orEmpty()
            if (cleanQuery.isNotEmpty()) {
                params.add("q=${encodeUriQueryParam(cleanQuery)}")
            }
            if (navigate && (hasCoords || cleanQuery.isNotEmpty())) {
                params.add("navigate=yes")
            }
            return prefix + params.joinToString("&")
        }

        fun buildYouTubeSearchUrl(
            query: String,
            isMusicApp: Boolean,
            mobileWeb: Boolean = false
        ): String {
            val encoded = encodeUriQueryParam(query)
            return when {
                isMusicApp -> "https://music.youtube.com/search?q=$encoded"
                mobileWeb -> "https://m.youtube.com/results?search_query=$encoded"
                else -> "https://www.youtube.com/results?search_query=$encoded"
            }
        }

        fun buildYouTubeWatchUrl(
            videoId: String,
            isMusicApp: Boolean,
            mobileWeb: Boolean = false
        ): String {
            val cleanId = videoId.trim()
            return when {
                isMusicApp -> "https://music.youtube.com/watch?v=$cleanId"
                mobileWeb -> "https://m.youtube.com/watch?v=$cleanId"
                else -> "https://www.youtube.com/watch?v=$cleanId"
            }
        }

        fun buildSpotifySearchUri(query: String): String =
            "spotify:search:${encodeUriQueryParam(query)}"

        fun buildSpotifySearchWebUrl(query: String): String =
            "https://open.spotify.com/search/${encodeUriQueryParam(query)}"

        private data class ScoredVideoCandidate(
            val match: YouTubeTrackMatch,
            val score: Int
        )

        /**
         * Parses the best playable video from an InnerTube `/youtubei/v1/search` JSON response
         * (supports both `WEB` `videoRenderer` and `WEB_REMIX` `musicResponsiveListItemRenderer`),
         * scoring candidates to filter out Shorts and live streams when music tracks exist.
         */
        fun parseFirstYouTubeVideoFromInnerTube(jsonBody: String): YouTubeTrackMatch? {
            if (jsonBody.isBlank()) return null
            val root = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return null
            val candidates = mutableListOf<ScoredVideoCandidate>()
            collectMusicListItems(root, candidates)
            collectVideoRenderers(root, candidates)
            return candidates.maxByOrNull { it.score }?.match
        }

        private fun collectVideoRenderers(node: Any?, out: MutableList<ScoredVideoCandidate>) {
            when (node) {
                is JSONObject -> {
                    val vr = node.optJSONObject("videoRenderer")
                    if (vr != null) {
                        val videoId = vr.optString("videoId", "").trim()
                        if (VIDEO_ID_REGEX.matches(videoId)) {
                            val title = extractRunsText(vr.optJSONObject("title")).ifBlank { null }
                            val artist = extractRunsText(vr.optJSONObject("ownerText")).ifBlank { null }
                            val score = scoreVideoRenderer(vr, title, artist)
                            out.add(
                                ScoredVideoCandidate(
                                    match = YouTubeTrackMatch(videoId = videoId, title = title, artist = artist),
                                    score = score
                                )
                            )
                        }
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        collectVideoRenderers(node.opt(keys.next()), out)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        collectVideoRenderers(node.opt(i), out)
                    }
                }
            }
        }

        private fun scoreVideoRenderer(vr: JSONObject, title: String?, artist: String?): Int {
            var score = 10
            val titleLower = title.orEmpty().lowercase(Locale.ROOT)
            val artistLower = artist.orEmpty().lowercase(Locale.ROOT)

            // Strongly penalize YouTube Shorts
            val hasReelEndpoint = vr.optJSONObject("navigationEndpoint")?.has("reelWatchEndpoint") == true
            if (hasReelEndpoint || titleLower.contains("#shorts") || titleLower.contains("#short")) {
                score -= 100
            }

            // Detect live streams via badges, thumbnail overlay, or view-count text
            val isLive = isLiveVideoRenderer(vr)
            if (isLive) {
                score -= 80
            }

            // Prefer typical song duration (1:30 .. 8:00 min); neutral when metadata absent
            val lengthText = extractRunsText(vr.optJSONObject("lengthText"))
            val durationSec = parseDurationSeconds(lengthText)
            if (durationSec != null) {
                score += when {
                    durationSec < 30 -> -90 // Likely Short / teaser
                    durationSec < 60 -> -30
                    durationSec in 90..480 -> 35
                    durationSec in 60..600 -> 20
                    durationSec > 1800 -> -35 // Long compilation / full stream
                    durationSec > 1200 -> -15
                    else -> 0
                }
            }

            // Mild preference for official audio / Topic / VEVO tracks
            if (titleLower.contains("official audio") ||
                titleLower.contains("áudio oficial") ||
                titleLower.contains("audio oficial") ||
                titleLower.contains("official video")
            ) {
                score += 12
            }
            if (artistLower.endsWith(" - topic") || artistLower.contains("vevo")) {
                score += 10
            }
            return score
        }

        private fun isLiveVideoRenderer(vr: JSONObject): Boolean {
            val badges = vr.optJSONArray("badges")
            if (badges != null) {
                for (i in 0 until badges.length()) {
                    val label = badges.optJSONObject(i)
                        ?.optJSONObject("metadataBadgeRenderer")
                        ?.optString("label", "")
                        .orEmpty()
                        .uppercase(Locale.ROOT)
                    if (label == "LIVE" || label == "AO VIVO" || label == "LIVE NOW") return true
                }
            }
            val overlays = vr.optJSONArray("thumbnailOverlays")
            if (overlays != null) {
                for (i in 0 until overlays.length()) {
                    val style = overlays.optJSONObject(i)
                        ?.optJSONObject("thumbnailOverlayTimeStatusRenderer")
                        ?.optString("style", "")
                        .orEmpty()
                        .uppercase(Locale.ROOT)
                    if (style == "LIVE") return true
                }
            }
            val viewText = extractRunsText(vr.optJSONObject("viewCountText")).lowercase(Locale.ROOT)
            return viewText.contains("assistindo") || viewText.contains("watching")
        }

        internal fun parseDurationSeconds(text: String): Int? {
            val clean = text.trim()
            if (clean.isEmpty() || !clean.contains(':')) return null
            val parts = clean.split(':').map { it.trim().toIntOrNull() ?: return null }
            return when (parts.size) {
                2 -> parts[0] * 60 + parts[1]
                3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                else -> null
            }
        }

        private fun collectMusicListItems(node: Any?, out: MutableList<ScoredVideoCandidate>) {
            when (node) {
                is JSONObject -> {
                    val item = node.optJSONObject("musicResponsiveListItemRenderer")
                    if (item != null) {
                        val videoId = item.optJSONObject("playlistItemData")?.optString("videoId", "")?.trim().orEmpty()
                        if (VIDEO_ID_REGEX.matches(videoId)) {
                            val cols = item.optJSONArray("flexColumns")
                            val title = cols?.optJSONObject(0)
                                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                                ?.optJSONObject("text")
                                ?.let { extractRunsText(it) }
                                ?.ifBlank { null }
                            val subtitle = cols?.optJSONObject(1)
                                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                                ?.optJSONObject("text")
                                ?.let { extractRunsText(it) }
                                ?.ifBlank { null }
                            var score = 50
                            val lowerSub = subtitle.orEmpty().lowercase(Locale.ROOT)
                            if (lowerSub.contains("música") || lowerSub.contains("song")) score += 15
                            if (lowerSub.contains("ao vivo") || lowerSub.contains("live")) score -= 25
                            out.add(
                                ScoredVideoCandidate(
                                    match = YouTubeTrackMatch(videoId = videoId, title = title, artist = subtitle),
                                    score = score
                                )
                            )
                        }
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        collectMusicListItems(node.opt(keys.next()), out)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        collectMusicListItems(node.opt(i), out)
                    }
                }
            }
        }

        private fun extractRunsText(obj: JSONObject?): String {
            if (obj == null) return ""
            obj.optString("simpleText", "").takeIf { it.isNotBlank() }?.let { return it.trim() }
            val runs = obj.optJSONArray("runs") ?: return ""
            return buildString {
                for (i in 0 until runs.length()) {
                    append(runs.optJSONObject(i)?.optString("text", "").orEmpty())
                }
            }.trim()
        }

        private suspend fun fetchTopYouTubeVideo(
            query: String,
            isMusicApp: Boolean,
            client: OkHttpClient = searchHttpClient
        ): YouTubeTrackMatch? = withContext(Dispatchers.IO) {
            val cacheKey = "${if (isMusicApp) "m" else "v"}:${query.trim().lowercase(Locale.ROOT)}"
            val now = cacheClockMs()
            synchronized(searchCacheLock) {
                val cached = searchCache[cacheKey]
                if (cached != null && now - cached.cachedAtMs in 0L..SEARCH_CACHE_TTL_MS) {
                    return@withContext cached.match
                }
            }

            val resolved = if (isMusicApp) {
                queryInnerTube(
                    client = client,
                    url = INNERTUBE_MUSIC_SEARCH_URL,
                    origin = "https://music.youtube.com",
                    clientName = INNERTUBE_MUSIC_CLIENT_NAME,
                    clientId = INNERTUBE_MUSIC_CLIENT_ID,
                    clientVersion = INNERTUBE_MUSIC_CLIENT_VERSION,
                    query = query
                )
            } else {
                null
            } ?: queryInnerTube(
                client = client,
                url = INNERTUBE_YOUTUBE_SEARCH_URL,
                origin = "https://www.youtube.com",
                clientName = INNERTUBE_WEB_CLIENT_NAME,
                clientId = INNERTUBE_WEB_CLIENT_ID,
                clientVersion = INNERTUBE_WEB_CLIENT_VERSION,
                query = query
            )

            if (resolved != null) {
                synchronized(searchCacheLock) {
                    searchCache[cacheKey] = CachedTrackEntry(resolved, cacheClockMs())
                }
            }
            resolved
        }

        private fun queryInnerTube(
            client: OkHttpClient,
            url: String,
            origin: String,
            clientName: String,
            clientId: String,
            clientVersion: String,
            query: String
        ): YouTubeTrackMatch? {
            val payload = JSONObject().apply {
                put(
                    "context",
                    JSONObject().put(
                        "client",
                        JSONObject()
                            .put("clientName", clientName)
                            .put("clientVersion", clientVersion)
                            .put("hl", "pt")
                            .put("gl", "BR")
                    )
                )
                put("query", query)
            }.toString()
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", INNERTUBE_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-YouTube-Client-Name", clientId)
                .header("X-YouTube-Client-Version", clientVersion)
                .header("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            return runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    parseFirstYouTubeVideoFromInnerTube(body)
                }
            }.getOrNull()
        }

        /** Single-quotes a string safely for POSIX `/system/bin/sh` used by `adb shell`. */
        fun shellQuote(value: String): String =
            "'" + value.replace("'", "'\\''") + "'"
    }

    // Testable platform hooks (default to live Android APIs)
    internal var packageInstalledChecker: (String) -> Boolean = { pkg ->
        runCatching {
            context.packageManager.getPackageInfo(pkg, 0) != null
        }.getOrDefault(false)
    }
    internal var getLaunchIntentProvider: (String) -> Intent? = { pkg ->
        runCatching { context.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
    }
    internal var intentResolver: (Intent) -> Boolean = { intent ->
        runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
    }
    internal var activityLauncher: (Intent) -> Boolean = { intent ->
        runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
    internal var adbShellRunner: suspend (String) -> ShellResult = { cmd ->
        adb.shell(cmd, prefs.adbHost, prefs.adbPort)
    }
    internal var activeOverlayYouTubePackageProvider: () -> String? = {
        val session = splitManager?.activeSession
        val isOverlay = session != null &&
            session.mode == FreeformSplitManager.MODE_OVERLAY &&
            overlayManager?.isSplitAppOverlayVisible() == true
        if (isOverlay) {
            val pkg = session!!.app2Pkg
            pkg.takeIf { isAnyYouTubePackage(it) }
        } else {
            null
        }
    }
    internal var overlayUrlLoader: (String) -> Boolean = { url ->
        overlayManager?.loadUrlInSplitAppOverlay(url) ?: false
    }
    internal var topVideoResolver: suspend (query: String, isMusicApp: Boolean) -> YouTubeTrackMatch? = { query, isMusicApp ->
        fetchTopYouTubeVideo(query, isMusicApp, httpClient)
    }

    /**
     * Opens Waze directly or initiates turn-by-turn navigation to a text query or coordinates.
     */
    suspend fun navigateWaze(
        query: String? = null,
        latitude: Double? = null,
        longitude: Double? = null,
        navigate: Boolean = true
    ): ExternalLaunchResult {
        if (!packageInstalledChecker(WAZE_PACKAGE)) {
            return ExternalLaunchResult(
                success = false,
                packageName = WAZE_PACKAGE,
                launchMode = "missing",
                message = "Waze ($WAZE_PACKAGE) não está instalado nesta central.",
                errorCode = "APP_NOT_INSTALLED"
            )
        }

        val cleanQuery = query?.trim().orEmpty()
        val hasCoords = latitude != null && longitude != null
        if (hasCoords && (latitude!! !in -90.0..90.0 || longitude!! !in -180.0..180.0)) {
            return ExternalLaunchResult(
                success = false,
                packageName = WAZE_PACKAGE,
                launchMode = "invalid",
                message = "Coordenadas inválidas para o Waze.",
                errorCode = "INVALID_ARGS"
            )
        }

        if (cleanQuery.isEmpty() && !hasCoords) {
            val launch = getLaunchIntentProvider(WAZE_PACKAGE)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null && activityLauncher(launch)) {
                return ExternalLaunchResult(
                    success = true,
                    packageName = WAZE_PACKAGE,
                    launchMode = MODE_OPEN_HOME,
                    message = "Waze aberto."
                )
            }
            return tryAdbViewFallback(
                pkg = WAZE_PACKAGE,
                uri = "waze://?",
                okMessage = "Waze aberto via ADB."
            )
        }

        val destinationLabel = when {
            cleanQuery.isNotEmpty() -> cleanQuery
            else -> String.format(Locale.US, "%.5f, %.5f", latitude, longitude)
        }

        // 1. Official Waze universal link (preferred on Android)
        val universalUri = buildWazeUniversalUri(cleanQuery.ifEmpty { null }, latitude, longitude, navigate)
        val universalIntent = Intent(Intent.ACTION_VIEW, Uri.parse(universalUri)).apply {
            setPackage(WAZE_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intentResolver(universalIntent) && activityLauncher(universalIntent)) {
            if (cleanQuery.isNotEmpty()) {
                br.com.songplus.companion.service.WazeRouteMonitor.recordRequestedDestination(cleanQuery)
            }
            val actionVerb = if (navigate) "Navegando no Waze para" else "Abrindo no Waze:"
            return ExternalLaunchResult(
                success = true,
                packageName = WAZE_PACKAGE,
                launchMode = MODE_UNIVERSAL_LINK,
                message = "$actionVerb $destinationLabel."
            )
        }

        // 2. Fallback: raw waze:// scheme
        val schemeUri = buildWazeSchemeUri(cleanQuery.ifEmpty { null }, latitude, longitude, navigate)
        val schemeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(schemeUri)).apply {
            setPackage(WAZE_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intentResolver(schemeIntent) && activityLauncher(schemeIntent)) {
            if (cleanQuery.isNotEmpty()) {
                br.com.songplus.companion.service.WazeRouteMonitor.recordRequestedDestination(cleanQuery)
            }
            val actionVerb = if (navigate) "Navegando no Waze para" else "Abrindo no Waze:"
            return ExternalLaunchResult(
                success = true,
                packageName = WAZE_PACKAGE,
                launchMode = MODE_SCHEME_URI,
                message = "$actionVerb $destinationLabel."
            )
        }

        // 3. Fallback: ADB am start (bypasses Android 10 background activity launch restriction)
        return tryAdbViewFallback(
            pkg = WAZE_PACKAGE,
            uri = universalUri,
            okMessage = if (navigate) "Navegando no Waze para $destinationLabel (via ADB)." else "Abrindo no Waze: $destinationLabel (via ADB)."
        ).also { result ->
            if (result.success && cleanQuery.isNotEmpty()) {
                br.com.songplus.companion.service.WazeRouteMonitor.recordRequestedDestination(cleanQuery)
            }
        }
    }

    /**
     * Searches (and optionally triggers autoplay) in YouTube ReVanced (or YouTube Music ReVanced
     * when `appPreference == "music"`). Reuses the active Overlay WebView when in `OVERLAY` mode.
     */
    suspend fun searchYouTubeMusic(
        query: String,
        appPreference: String = "auto",
        autoplay: Boolean = true,
        preferOverlay: Boolean = true
    ): ExternalLaunchResult {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return ExternalLaunchResult(
                success = false,
                packageName = "",
                launchMode = "invalid",
                message = "Informe o nome da música, artista ou vídeo para buscar.",
                errorCode = "INVALID_ARGS"
            )
        }

        val normalizedApp = appPreference.trim().lowercase(Locale.ROOT)
        if (normalizedApp == "spotify") {
            return searchSpotify(cleanQuery)
        }
        // 1. Reuse active Overlay WebView if user is already in Split Overlay mode with YouTube/ReVanced/Morphe
        if (preferOverlay && normalizedApp != "music_native") {
            val overlayPkg = activeOverlayYouTubePackageProvider()
            if (!overlayPkg.isNullOrBlank()) {
                val useMusicWeb = normalizedApp == "music" || isYouTubeMusicPackage(overlayPkg)
                val resolved = if (autoplay) {
                    runCatching { topVideoResolver(cleanQuery, useMusicWeb) }.getOrNull()
                } else {
                    null
                }
                val url = if (resolved != null) {
                    buildYouTubeWatchUrl(resolved.videoId, isMusicApp = useMusicWeb, mobileWeb = true)
                } else {
                    buildYouTubeSearchUrl(cleanQuery, isMusicApp = useMusicWeb, mobileWeb = true)
                }
                if (overlayUrlLoader(url)) {
                    val label = if (useMusicWeb) "YouTube Music (Overlay)" else "YouTube (Overlay)"
                    val displayTitle = resolved?.title?.takeIf { it.isNotBlank() } ?: cleanQuery
                    return ExternalLaunchResult(
                        success = true,
                        packageName = overlayPkg,
                        launchMode = MODE_OVERLAY_WEB,
                        message = if (resolved != null) {
                            "Reproduzindo \"$displayTitle\" na janela flutuante do $label."
                        } else {
                            "Busca por \"$cleanQuery\" carregada na janela flutuante do $label."
                        },
                        videoId = resolved?.videoId,
                        title = resolved?.title
                    )
                }
            }
        }

        // 2. Resolve installed package — defaults strictly to YouTube ReVanced/RVX/Morphe (YOUTUBE_CANDIDATES)
        val pkg = resolveYouTubePackage(normalizedApp)
            ?: return ExternalLaunchResult(
                success = false,
                packageName = if (normalizedApp == "music") YOUTUBE_MUSIC_CANDIDATES.first() else YOUTUBE_CANDIDATES.first(),
                launchMode = "missing",
                message = if (normalizedApp == "music") {
                    "YouTube Music ReVanced (ou oficial) não está instalado nesta central."
                } else {
                    "YouTube ReVanced/Morphe (ou compatível) não está instalado nesta central."
                },
                errorCode = "APP_NOT_INSTALLED"
            )

        val isMusicApp = isYouTubeMusicPackage(pkg)
        val appLabel = when {
            pkg == "app.revanced.android.youtube" -> "YouTube ReVanced"
            pkg == "app.rvx.android.youtube" -> "YouTube RVX"
            pkg == "app.morphe.android.youtube" -> "YouTube Morphe"
            pkg == "app.revanced.android.apps.youtube.music" -> "YouTube Music ReVanced"
            pkg == "app.rvx.android.apps.youtube.music" -> "YouTube Music RVX"
            pkg == "app.morphe.android.apps.youtube.music" -> "YouTube Music Morphe"
            isMusicApp -> "YouTube Music"
            else -> "YouTube"
        }

        // 3. When autoplay is desired, resolve the top videoId and launch via ACTION_VIEW watch?v=<id>.
        //    This bypasses YouTube's GoodIntentions sanitizer, which drops the `query` extra from
        //    MEDIA_PLAY_FROM_SEARCH and ACTION_SEARCH for third-party callers.
        if (autoplay) {
            val resolved = runCatching { topVideoResolver(cleanQuery, isMusicApp) }.getOrNull()
            if (resolved != null) {
                val watchUrl = buildYouTubeWatchUrl(resolved.videoId, isMusicApp = isMusicApp, mobileWeb = false)
                val displayTitle = resolved.title?.takeIf { it.isNotBlank() } ?: cleanQuery
                val watchIntent = Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).apply {
                    setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                if (intentResolver(watchIntent) && activityLauncher(watchIntent)) {
                    return ExternalLaunchResult(
                        success = true,
                        packageName = pkg,
                        launchMode = MODE_PLAY_VIDEO,
                        message = "Reproduzindo \"$displayTitle\" no $appLabel.",
                        videoId = resolved.videoId,
                        title = resolved.title
                    )
                }
                val adbWatchRes = tryAdbViewFallback(
                    pkg = pkg,
                    uri = watchUrl,
                    okMessage = "Reproduzindo \"$displayTitle\" no $appLabel (via ADB).",
                    videoId = resolved.videoId,
                    title = resolved.title
                )
                if (adbWatchRes.success) return adbWatchRes
            }
        }

        // 4. Fallback: ACTION_VIEW search results URL directly inside target app (URI param is NOT dropped)
        val searchUrl = buildYouTubeSearchUrl(cleanQuery, isMusicApp = isMusicApp, mobileWeb = false)
        val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(searchUrl)).apply {
            setPackage(pkg)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intentResolver(viewIntent) && activityLauncher(viewIntent)) {
            return ExternalLaunchResult(
                success = true,
                packageName = pkg,
                launchMode = MODE_VIEW_RESULTS,
                message = "Resultados de \"$cleanQuery\" abertos no $appLabel."
            )
        }

        // 5. Final fallback: ADB am start ACTION_VIEW (handles background launch restriction on Android 10)
        return tryAdbViewFallback(
            pkg = pkg,
            uri = searchUrl,
            okMessage = "Resultados de \"$cleanQuery\" abertos no $appLabel (via ADB)."
        )
    }

    /**
     * Opens search inside Spotify (`spotify:search:<query>`) with fallback to `open.spotify.com`
     * `ACTION_VIEW` and ADB `am start`.
     */
    suspend fun searchSpotify(query: String): ExternalLaunchResult {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return ExternalLaunchResult(
                success = false,
                packageName = SPOTIFY_PACKAGE,
                launchMode = "invalid",
                message = "Informe o nome da música, artista ou playlist para buscar no Spotify.",
                errorCode = "INVALID_ARGS"
            )
        }
        if (!packageInstalledChecker(SPOTIFY_PACKAGE)) {
            return ExternalLaunchResult(
                success = false,
                packageName = SPOTIFY_PACKAGE,
                launchMode = "missing",
                message = "Spotify ($SPOTIFY_PACKAGE) não está instalado nesta central.",
                errorCode = "APP_NOT_INSTALLED"
            )
        }

        val schemeUri = buildSpotifySearchUri(cleanQuery)
        val schemeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(schemeUri)).apply {
            setPackage(SPOTIFY_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intentResolver(schemeIntent) && activityLauncher(schemeIntent)) {
            return ExternalLaunchResult(
                success = true,
                packageName = SPOTIFY_PACKAGE,
                launchMode = MODE_SCHEME_URI,
                message = "Busca por \"$cleanQuery\" aberta no Spotify."
            )
        }

        val webUri = buildSpotifySearchWebUrl(cleanQuery)
        val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(webUri)).apply {
            setPackage(SPOTIFY_PACKAGE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (intentResolver(webIntent) && activityLauncher(webIntent)) {
            return ExternalLaunchResult(
                success = true,
                packageName = SPOTIFY_PACKAGE,
                launchMode = MODE_VIEW_RESULTS,
                message = "Busca por \"$cleanQuery\" aberta no Spotify."
            )
        }

        return tryAdbViewFallback(
            pkg = SPOTIFY_PACKAGE,
            uri = schemeUri,
            okMessage = "Busca por \"$cleanQuery\" aberta no Spotify (via ADB)."
        )
    }

    internal fun resolveYouTubePackage(normalizedApp: String): String? {
        val candidates = when (normalizedApp) {
            "music" -> YOUTUBE_MUSIC_CANDIDATES + YOUTUBE_CANDIDATES + EXTRA_OPEN_SOURCE_YT_CANDIDATES
            // "auto" and "youtube" strictly prefer YouTube ReVanced/RVX/Morphe first
            else -> YOUTUBE_CANDIDATES + YOUTUBE_MUSIC_CANDIDATES + EXTRA_OPEN_SOURCE_YT_CANDIDATES
        }
        return candidates.firstOrNull { packageInstalledChecker(it) }
    }

    private suspend fun tryAdbViewFallback(
        pkg: String,
        uri: String,
        okMessage: String,
        videoId: String? = null,
        title: String? = null
    ): ExternalLaunchResult {
        val cmd = "am start -a android.intent.action.VIEW -d ${shellQuote(uri)} -p ${shellQuote(pkg)}"
        val res = runCatching { adbShellRunner(cmd) }.getOrNull()
        val combined = "${res?.output.orEmpty()} ${res?.error.orEmpty()}"
        return if (res?.isSuccess == true && !combined.contains("Error type") && !combined.contains("does not exist")) {
            ExternalLaunchResult(
                success = true,
                packageName = pkg,
                launchMode = MODE_ADB_FALLBACK,
                message = okMessage,
                videoId = videoId,
                title = title
            )
        } else {
            ExternalLaunchResult(
                success = false,
                packageName = pkg,
                launchMode = MODE_ADB_FALLBACK,
                message = "Não foi possível abrir $pkg (${combined.trim().ifBlank { "ADB indisponível" }}).",
                errorCode = "LAUNCH_FAILED"
            )
        }
    }
}
