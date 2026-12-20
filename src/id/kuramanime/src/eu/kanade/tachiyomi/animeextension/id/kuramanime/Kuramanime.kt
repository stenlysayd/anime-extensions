package eu.kanade.tachiyomi.animeextension.id.kuramanime

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.doodextractor.DoodExtractor
import aniyomi.lib.filemoonextractor.FilemoonExtractor
import aniyomi.lib.megaextractor.MegaExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.utils.ParsedAnimeHttpLegacySource
import keiyoushi.utils.addEditTextPreference
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.IOException

class Kuramanime :
    ParsedAnimeHttpLegacySource(),
    ConfigurableAnimeSource {
    override val name = "Kuramanime"

    override val baseUrl: String
        get() = manualHost()?.let { "https://$it" }
            ?: preferences.getString(ACTIVE_HOST, null)?.takeIf(::knownHost)?.let { "https://$it" }
            ?: DEFAULT_URL

    private fun manualHost() = preferences.getString(DOMAIN, null)?.let(::parseHost)

    private fun parseHost(value: String): String? {
        val url = value.trim().removePrefix("https://").let { "https://$it" }.toHttpUrlOrNull() ?: return null
        return url.host.takeIf {
            url.port == 443 && url.encodedPath == "/" && url.query == null && url.fragment == null &&
                url.username.isEmpty() && url.password.isEmpty() && it.substringBeforeLast('.').substringAfterLast('.') == "kuramanime" && '.' in it
        }
    }

    private fun knownHost(host: String) = MIRRORS.any { host == it || host.endsWith(".$it") }

    // Read preferences per request so a settings change never leaves a stale client or Referer.
    override val client by lazy { super.client.newBuilder().addInterceptor(::loadPage).build() }

    private fun loadPage(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val manual = manualHost()
        if (request.method != "GET" || (!knownHost(url.host) && url.host != manual) ||
            url.pathSegments.first() !in PAGE_PATHS || url.encodedPath.endsWith("/check-episode")
        ) {
            return chain.proceed(request)
        }

        // Only retry read-only HTML navigation. Never replay a player POST on another host.
        val hosts = if (manual == null) listOf(url.host, *MIRRORS).distinct() else listOf(manual)
        for (host in hosts) {
            val target = url.newBuilder().host(host).build()
            val response = try {
                chain.proceed(request.newBuilder().url(target).build())
            } catch (e: IOException) {
                if (chain.call().isCanceled() || host == hosts.last()) throw e
                continue
            }
            val final = response.request.url
            val trusted = final.isHttps && final.port == 443 && (knownHost(final.host) || final.host == manual)
            if (trusted && !response.isSuccessful && (response.code !in RETRY_STATUS || host == hosts.last())) {
                return response
            }
            if (trusted && response.isSuccessful && final.encodedPath.trimEnd('/') == url.encodedPath.trimEnd('/')) {
                val valid = try {
                    val page = response.peekBody(128 * 1024L).string()
                    page.contains("Kuramanime", ignoreCase = true) &&
                        Jsoup.parse(page).selectFirst("input#appName[value=Kuramanime], meta[property=og:site_name][content=Kuramanime]") != null
                } catch (e: IOException) {
                    response.close()
                    if (chain.call().isCanceled() || host == hosts.last()) throw e
                    continue
                }
                if (valid) {
                    if (manual == null && final.host != url.host) {
                        preferences.edit().putString(ACTIVE_HOST, final.host).apply()
                    }
                    return response
                }
            }
            response.close()
        }
        throw IOException("Domain Kuramanime tidak tersedia. Periksa pengaturan domain.")
    }

    override val lang = "id"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    // ============================== Popular ===============================
    override fun popularAnimeRequest(page: Int) = GET("$baseUrl/anime?order_by=most_viewed&page=$page", headers)

    override fun popularAnimeSelector() = "div#animeList div.product__item, div#animeList div.filter__gallery > a"

    override fun popularAnimeFromElement(element: Element) = SAnime.create().apply {
        val link = if (element.tagName() == "a") {
            element
        } else {
            element.selectFirst("div.product__item__text h5 a, a")!!
        }
        setUrlWithoutDomain(link.attr("href").substringBefore("/episode/"))
        thumbnail_url = element.selectFirst("div.product__item__pic, div.product__sidebar__view__item, [data-setbg]")
            ?.attr("data-setbg")
        title = element.selectFirst("div.product__item__text h5 a, h5.sidebar-title-h5, h5")
            ?.text()
            ?.trim()
            ?.ifBlank { null }
            ?: link.text().trim()
    }

    override fun popularAnimeNextPageSelector() = "div.product__pagination a.page__link:has(i.fa-angle-right)"

    // =============================== Latest ===============================
    override fun latestUpdatesRequest(page: Int) = GET("$baseUrl/anime?order_by=updated&page=$page", headers)

    override fun latestUpdatesSelector() = popularAnimeSelector()

    override fun latestUpdatesFromElement(element: Element) = popularAnimeFromElement(element)

    override fun latestUpdatesNextPageSelector() = popularAnimeNextPageSelector()

    // =============================== Search ===============================
    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = KuramanimeFilters.getSearchParameters(filters)
        val url = baseUrl.toHttpUrl().newBuilder().apply {
            when {
                query.isNotBlank() -> {
                    addPathSegment("anime")
                    addQueryParameter("search", query)
                }
                params.quick.isNotEmpty() -> {
                    addPathSegment("quick")
                    addPathSegment(params.quick)
                }
                params.propertyValue.isNotEmpty() -> {
                    addPathSegment("properties")
                    addPathSegment(params.propertyType)
                    addPathSegment(params.propertyValue)
                    addQueryParameter("from_property", "1")
                }
                else -> {
                    addPathSegment("anime")
                }
            }
            addQueryParameter("order_by", params.orderBy)
            addQueryParameter("page", page.toString())
        }.build()

        return GET(url, headers)
    }

    override fun searchAnimeSelector() = popularAnimeSelector()

    override fun searchAnimeFromElement(element: Element) = popularAnimeFromElement(element)

    override fun searchAnimeNextPageSelector() = popularAnimeNextPageSelector()

    override fun getFilterList(): AnimeFilterList = KuramanimeFilters.getFilterList()

    // =========================== Anime Details ============================
    override fun animeDetailsParse(document: Document) = SAnime.create().apply {
        thumbnail_url = document.selectFirst("div.anime__details__pic[data-setbg], div.anime__details__pic__mobile[data-setbg]")?.attr("data-setbg")

        val details = document.selectFirst("div.anime__details__text")!!

        title = details.selectFirst("div > h3")!!.text().replace("Judul: ", "")

        val infos = details.selectFirst("div.anime__details__widget")!!
        artist = infos.select("li:contains(Studio:) > a").eachText().joinToString().takeUnless(String::isEmpty)
        status = parseStatus(infos.selectFirst("li:contains(Status:) > a")?.text())

        genre = infos.select("li:contains(Genre:) > a, li:contains(Tema:) > a, li:contains(Demografis:) > a")
            .eachText()
            .joinToString { it.trimEnd(',', ' ') }
            .takeUnless(String::isEmpty)

        description = buildString {
            details.selectFirst("p#synopsisField")?.text()?.also(::append)

            details.selectFirst("div.anime__details__title > span")?.text()
                ?.also { append("\n\nAlternative names: $it\n") }

            infos.select("ul > li").eachText().forEach { append("\n$it") }
        }
    }

    private fun parseStatus(statusString: String?): Int = when (statusString) {
        "Sedang Tayang" -> SAnime.ONGOING
        "Selesai Tayang" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    // ============================== Episodes ==============================
    override fun episodeListParse(response: Response): List<SEpisode> {
        val document = response.useAsJsoup()

        val html = document.selectFirst(episodeListSelector())?.attr("data-content")
            ?: return emptyList()

        val newDoc = Jsoup.parse(html)

        val limits = newDoc.select("a.btn-secondary")

        return when {
            limits.isEmpty() -> { // 12 episodes or less
                newDoc.select("a")
                    .filterNot { it.attr("href").contains("batch") }
                    .map(::episodeFromElement)
                    .reversed()
            }

            else -> { // More than 12 episodes
                val (start, end) = limits.eachText().take(2).map {
                    it.filter(Char::isDigit).toInt()
                }

                val location = document.location()

                (end downTo start).map { episodeNumber ->
                    SEpisode.create().apply {
                        name = "Ep $episodeNumber"
                        episode_number = episodeNumber.toFloat()
                        setUrlWithoutDomain("$location/episode/$episodeNumber")
                    }
                }
            }
        }
    }

    override fun episodeListSelector() = "a#episodeLists"

    override fun episodeFromElement(element: Element) = SEpisode.create().apply {
        setUrlWithoutDomain(element.attr("href"))
        name = element.text()
        episode_number = name.filter(Char::isDigit).toFloatOrNull() ?: 1F
    }

    // ============================ Video Links =============================

    /**
     * The site only renders the hoster list in the episode HTML. The actual player is returned
     * by a signed POST to the episode URL, which needs:
     *  - the `page` value from the `#checkEp` route,
     *  - the short-lived page token from [AUTH_PATH],
     *  - the build-specific body signature in [AUTH_SIGNATURE].
     */
    private val serverKeys = linkedMapOf(
        "kuramadrive" to "Kuramadrive S1",
        "mega" to "Mega",
        "doodstream" to "Doodstream",
        "filemoon" to "Filemoon",
    )

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val fromPage = try {
            val document = client.newCall(GET(baseUrl + episode.url, headers)).awaitSuccess().useAsJsoup()
            document.select("select#changeServer > option")
                .mapNotNull { option ->
                    val key = option.attr("value")
                    val label = serverKeys[key] ?: return@mapNotNull null
                    Hoster(hosterName = label, internalData = "${episode.url}|$key")
                }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

        val list = fromPage.ifEmpty {
            serverKeys.map { (key, label) -> Hoster(hosterName = label, internalData = "${episode.url}|$key") }
        }

        return list.sortedByDescending { it.internalData.endsWith("|kuramadrive") }
    }

    override suspend fun getVideoList(episode: SEpisode): List<Video> = getVideoList(
        Hoster(
            hosterName = serverKeys.getValue("kuramadrive"),
            internalData = "${episode.url}|kuramadrive",
        ),
    ).sortVideos()

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.internalData.split('|', limit = 2)
        if (parts.size != 2) return emptyList()
        val (episodePath, serverKey) = parts

        return try {
            val response = client.newCall(GET(baseUrl + episodePath, headers)).awaitSuccess()
            // A domain redirect on the player POST can turn it into a GET without video sources.
            val episodeUrl = response.request.url
            val document = response.useAsJsoup()
            val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content")
            val checkUrl = document.selectFirst("#checkEp")?.let { episodeUrl.resolve(it.attr("value")) }
                ?.takeIf { it.isHttps && it.host == episodeUrl.host && it.port == episodeUrl.port }
                ?: return emptyList()
            val page = client.newCall(GET(checkUrl.toString(), headers)).awaitSuccess()
                .bodyString()
                .trim('"')
                .toIntOrNull() ?: 1
            val pageToken = fetchPageToken(episodeUrl) ?: return emptyList()

            val playerHeaders = headers.newBuilder()
                .set("Referer", episodeUrl.toString())
                .set("X-Requested-With", "XMLHttpRequest")
                .apply { csrfToken?.takeIf(String::isNotBlank)?.let { set("X-CSRF-TOKEN", it) } }
                .build()

            val playerUrl = episodeUrl.newBuilder()
                .addQueryParameter(PAGE_TOKEN_KEY, pageToken)
                .addQueryParameter(STREAM_SERVER_KEY, serverKey)
                .addQueryParameter("page", page.toString())
                .build()

            val request = Request.Builder()
                .url(playerUrl)
                .headers(playerHeaders)
                .post(FormBody.Builder().add("authorization", AUTH_SIGNATURE).build())
                .build()

            val playerDocument = client.newCall(request).awaitSuccess().useAsJsoup()

            val videos = when (serverKey) {
                "kuramadrive" -> parseKDrive(playerDocument, hoster.hosterName)
                "mega" -> extractMega(playerDocument)
                "filemoon" -> extractFilemoon(playerDocument, hoster.hosterName)
                "doodstream" -> extractDood(playerDocument)
                else -> emptyList()
            }
            videos.sortVideos()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun fetchPageToken(episode: HttpUrl): String? {
        for (path in listOf(AUTH_PATH, "$AUTH_PATH.txt")) {
            val url = episode.resolve("/$path") ?: continue
            val token = client.newCall(GET(url.toString(), headers)).await().use { response ->
                if (!response.isSuccessful && response.code !in listOf(404, 410)) return null
                if (response.isSuccessful) parseToken(response.bodyString()) else null
            }
            if (token != null) return token
        }
        return null
    }

    private fun parseToken(body: String): String? {
        val text = body.trim().removePrefix("\uFEFF").trim()
        if (text.length !in 1..16384) return null
        if (text.first() !in "{[\"") return validToken(text)
        return try {
            tokenValue(text.parseAs<JsonElement>(), 0)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun tokenValue(value: JsonElement, depth: Int): String? {
        if (depth > 4) return null
        return when (value) {
            is JsonPrimitive -> if (value.isString) validToken(value.content.trim()) else null
            is JsonArray -> value.singleOrNull()?.let { tokenValue(it, depth + 1) }
            is JsonObject -> TOKEN_KEYS.firstNotNullOfOrNull { key ->
                value.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
                    ?.value?.let { tokenValue(it, depth + 1) }
            }
        }
    }

    private fun validToken(value: String) = value.takeIf {
        it.length in 1..2048 && it.lowercase() !in INVALID_TOKENS &&
            it.all { c -> c.isLetterOrDigit() || c in "-_.~+/=%" }
    }

    private fun parseKDrive(document: Document, hosterName: String): List<Video> {
        val player = document.selectFirst("video#player") ?: return emptyList()

        val hlsUrl = player.attr("data-hls-src").trim()
        if (hlsUrl.isNotEmpty()) {
            return listOf(
                Video(
                    videoUrl = hlsUrl,
                    videoTitle = "$hosterName - HLS",
                    headers = headers,
                ),
            )
        }

        return player.select("source[src]").mapNotNull { source ->
            val url = source.absUrl("src").ifBlank { source.attr("src") }
            if (url.isBlank()) return@mapNotNull null
            val quality = source.attr("size").trim().ifBlank { "Auto" }
            Video(
                videoUrl = url,
                videoTitle = "$hosterName - ${quality}p",
                headers = headers,
            )
        }
    }

    private suspend fun extractMega(document: Document): List<Video> {
        val embedUrl = playerIframe(document) ?: return emptyList()
        return MegaExtractor(client, headers).videosFromUrl(normalizeMegaUrl(embedUrl))
    }

    private fun extractFilemoon(document: Document, hosterName: String): List<Video> {
        val embedUrl = playerIframe(document) ?: return emptyList()
        return FilemoonExtractor(client).videosFromUrl(
            url = embedUrl,
            prefix = "$hosterName - ",
            headers = headers,
        )
    }

    private fun extractDood(document: Document): List<Video> {
        val embedUrl = playerIframe(document) ?: return emptyList()
        return DoodExtractor(client).videosFromUrl(embedUrl)
    }

    private fun playerIframe(document: Document): String? = document.selectFirst("#animeVideoPlayer iframe[src], div.video-content iframe[src], iframe[src]")
        ?.let { it.absUrl("src").ifBlank { it.attr("src") } }
        ?.takeIf(String::isNotBlank)

    private fun normalizeMegaUrl(url: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val lastSegment = parsed.pathSegments.lastOrNull().orEmpty()
        if (!lastSegment.contains('!')) return url
        val (fileId, key) = lastSegment.split('!', limit = 2)
        return "https://mega.nz/file/$fileId#$key"
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality) }
                .thenByDescending { getResolution(it.videoTitle) },
        )
    }

    private fun getResolution(title: String): Int {
        val match = REGEX_QUALITY.find(title) ?: return 0
        return match.groupValues[1].toIntOrNull() ?: 0
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addEditTextPreference(
            key = DOMAIN,
            default = "",
            title = "Domain Kuramanime",
            summary = manualHost() ?: "Otomatis ($baseUrl)",
            getSummary = { parseHost(it) ?: "Otomatis" },
            dialogMessage = "Masukkan domain Kuramanime tanpa path, misalnya kuramanime.bet. Kosongkan untuk kembali ke mode otomatis.",
            validate = { it.isBlank() || parseHost(it) != null },
            validationMessage = { "Gunakan domain HTTPS Kuramanime tanpa path." },
            onComplete = { preferences.edit().remove(ACTIVE_HOST).apply() },
        )
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"

            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)
    }

    companion object {
        private const val DEFAULT_URL = "https://v21.kuramanime.bet"
        private const val DOMAIN = "domain_override"
        private const val ACTIVE_HOST = "active_host"
        private val MIRRORS = arrayOf("kuramanime.bet", "kuramanime.blog")
        private val PAGE_PATHS = setOf("anime", "quick", "properties")
        private val RETRY_STATUS = setOf(404, 410, 502, 503, 504)
        private val TOKEN_KEYS = listOf("token", "page_token", "pageToken", "stream_token", "streamToken", "data", "result", "payload", "value")
        private val INVALID_TOKENS = setOf("null", "true", "false", "error", "undefined")
        private const val AUTH_PATH = "assets/Ks6sqSgloPTlHMl"
        private const val AUTH_SIGNATURE = "kJuHHkaqcBFXiGMHQf6bJw8YAyDcwGD8Ur"
        private const val PAGE_TOKEN_KEY = "Ub3BzhijicHXZdv"
        private const val STREAM_SERVER_KEY = "C2XAPerzX1BM7V9"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = PREF_QUALITY_ENTRIES
        private val REGEX_QUALITY = Regex("""(\d+)p""")
    }
}
