package eu.kanade.tachiyomi.animeextension.ar.witanime

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder
import java.security.MessageDigest

class WitAnime : AnimeHttpSource() {

    override val name = "WitAnime"
    override val baseUrl = "https://witanime.site"
    override val lang = "ar"
    override val supportsLatest = true

    private val json: Json by injectLazy()

    @Serializable
    private data class SourcesResponse(
        val players: Map<String, List<SourceEntry>> = emptyMap(),
        val downloads: Map<String, List<SourceEntry>> = emptyMap(),
    )

    @Serializable
    private data class SourceEntry(
        val token: String = "",
        val label: String = "",
        val version: String = "sub",
        val lang: String = "jp",
    )

    @Serializable
    private data class WorkuploadPuzzleResp(
        val data: WorkuploadPuzzleData,
    )

    @Serializable
    private data class WorkuploadPuzzleData(
        val puzzle: String,
        val range: Int,
        val find: List<String>,
    )

    @Serializable
    private data class WorkuploadServerResp(
        val data: WorkuploadServerData,
    )

    @Serializable
    private data class WorkuploadServerData(
        val url: String,
    )

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", DESKTOP_UA)
        .add("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")
        .add("Sec-CH-UA", "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
        .add("Sec-CH-UA-Mobile", "?0")
        .add("Sec-CH-UA-Platform", "\"Windows\"")

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/browse?page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val animes = doc.select("a[href*='/anime/'], a[href*='/movie/']").mapNotNull { el ->
            val href = el.attr("abs:href")
            val title = el.selectFirst("h3")?.text()?.trim() ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = el.selectFirst("img")?.attr("abs:src")
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, animes.size >= 20)
    }

    override fun latestUpdatesRequest(page: Int): Request = GET(baseUrl, headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        GET("$baseUrl/search?q=${URLEncoder.encode(query, "UTF-8")}&page=$page", headers)

    override fun searchAnimeParse(response: Response): AnimesPage = popularAnimeParse(response)

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = response.asJsoup()
        return SAnime.create().apply {
            title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
            description = doc.selectFirst("meta[name=description]")?.attr("content")
            thumbnail_url = doc.selectFirst("meta[property='og:image']")?.attr("content")
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = response.asJsoup()
        val slug = response.request.url.encodedPath.trimEnd('/').substringAfterLast('/')
        return doc.select("a[href*='/watch/$slug/']").mapNotNull { el ->
            val href = el.attr("abs:href")
            val numStr = href.trimEnd('/').substringAfterLast('/')
            val num = numStr.toFloatOrNull() ?: return@mapNotNull null
            SEpisode.create().apply {
                setUrlWithoutDomain(href)
                episode_number = num
                name = "الحلقة $numStr"
            }
        }.distinctBy { it.url }.sortedByDescending { it.episode_number }
    }

    override fun videoListParse(response: Response): List<Video> {
        val epUrl = response.request.url.toString()
        val html = response.body.string()
        val csrf = CSRF_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()

        val ajaxHeaders = headersBuilder()
            .set("Origin", baseUrl)
            .set("Referer", epUrl)
            .set("Accept", "application/json")
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "same-origin")
            .set("X-CSRF-TOKEN", csrf)
            .build()

        val sourcesBody = client.newCall(
            Request.Builder()
                .url("$epUrl/sources")
                .post(ByteArray(0).toRequestBody(null))
                .headers(ajaxHeaders)
                .build(),
        ).execute().body.string()

        val parsed = json.decodeFromString<SourcesResponse>(sourcesBody)
        val noRedirectClient = client.newBuilder().followRedirects(false).build()
        val videos = mutableListOf<Video>()

        for (quality in listOf("FHD", "HD", "SD", "4K")) {
            val entries = parsed.downloads[quality].orEmpty()
            for (entry in entries) {
                val label = entry.label.lowercase()
                if (label !in SUPPORTED_HOSTERS) continue

                client.newCall(
                    Request.Builder()
                        .url("$baseUrl/watch/download-source/${entry.token}")
                        .post(ByteArray(0).toRequestBody(null))
                        .headers(ajaxHeaders)
                        .build(),
                ).execute().close()

                val gateHeaders = headersBuilder()
                    .set("Referer", epUrl)
                    .set("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                    .set("Sec-Fetch-Dest", "document")
                    .set("Sec-Fetch-Mode", "navigate")
                    .set("Sec-Fetch-Site", "same-origin")
                    .build()

                val gateResp = noRedirectClient.newCall(
                    GET("$baseUrl/watch/download-gate/${entry.token}", gateHeaders),
                ).execute()
                val hostUrl = gateResp.header("Location")
                gateResp.close()
                if (hostUrl.isNullOrBlank()) continue

                extractHoster(label, hostUrl, quality)?.let(videos::add)
            }
        }
        return videos
    }

    private fun extractHoster(name: String, url: String, quality: String): Video? = runCatching {
        when (name) {
            "pixeldrain" -> {
                val id = url.trimEnd('/').substringAfterLast('/')
                val direct = "https://pixeldrain.com/api/file/$id"
                Video(direct, "Pixeldrain - $quality", direct)
            }
            "yourupload" -> {
                val id = url.trimEnd('/').substringAfterLast('/')
                val embedHeaders = Headers.Builder().add("User-Agent", DESKTOP_UA).add("Referer", "https://www.yourupload.com/").build()
                val html = client.newCall(GET("https://www.yourupload.com/embed/$id", embedHeaders)).execute().body.string()
                val direct = YOURUPLOAD_FILE_REGEX.find(html)?.groupValues?.get(1) ?: return null
                Video(direct, "YourUpload - $quality", direct, embedHeaders)
            }
            "mediafire" -> {
                val html = client.newCall(GET(url, headers)).execute().body.string()
                val direct = MEDIAFIRE_REGEX.find(html)?.groupValues?.get(1) ?: return null
                if (direct.endsWith(".zip", ignoreCase = true)) return null
                Video(direct, "MediaFire - $quality", direct)
            }
            "workupload" -> {
                val direct = solveWorkupload(url) ?: return null
                val dlHeaders = Headers.Builder().add("User-Agent", DESKTOP_UA).add("Referer", "https://workupload.com/").build()
                Video(direct, "Workupload - $quality", direct, dlHeaders)
            }
            else -> null
        }
    }.getOrNull()

    private fun solveWorkupload(pageUrl: String): String? {
        val wuClient: OkHttpClient = client
        wuClient.newCall(GET(pageUrl, headers)).execute().close()
        val puzzleJson = wuClient.newCall(GET("https://workupload.com/puzzle", headers)).execute().body.string()
        val pData = json.decodeFromString<WorkuploadPuzzleResp>(puzzleJson).data
        val findSet = pData.find.toHashSet()
        val digest = MessageDigest.getInstance("SHA-256")
        val found = mutableListOf<String>()
        for (i in 0 until pData.range) {
            val bytes = digest.digest((pData.puzzle + i).toByteArray(Charsets.UTF_8))
            val hex = bytes.joinToString("") { "%02x".format(it) }
            if (hex in findSet) {
                found.add(i.toString())
                if (found.size == findSet.size) break
            }
        }
        val captchaBody = FormBody.Builder().add("captcha", found.joinToString(" ") + " ").build()
        wuClient.newCall(
            Request.Builder()
                .url("https://workupload.com/captcha")
                .post(captchaBody)
                .header("User-Agent", DESKTOP_UA)
                .header("Referer", pageUrl)
                .header("Origin", "https://workupload.com")
                .header("X-Requested-With", "XMLHttpRequest")
                .build(),
        ).execute().close()

        val archiveHtml = wuClient.newCall(GET(pageUrl, headers)).execute().body.string()
        val filePath = Regex("""href="(/file/[^"]+)"""").find(archiveHtml)?.groupValues?.get(1)
        val fileId = filePath?.substringAfterLast('/') ?: pageUrl.substringAfterLast('/')
        val apiJson = wuClient.newCall(
            GET(
                "https://workupload.com/api/file/getDownloadServer/$fileId",
                Headers.Builder()
                    .add("User-Agent", DESKTOP_UA)
                    .add("Referer", "https://workupload.com/start/$fileId")
                    .add("X-Requested-With", "XMLHttpRequest")
                    .build(),
            ),
        ).execute().body.string()
        return json.decodeFromString<WorkuploadServerResp>(apiJson).data.url
    }

    companion object {
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val SUPPORTED_HOSTERS = setOf("pixeldrain", "yourupload", "workupload", "mediafire")
        private val CSRF_REGEX = Regex("""meta name=['"]csrf-token['"] content=['"]([^'"]+)['"]""")
        private val YOURUPLOAD_FILE_REGEX = Regex("""file\s*:\s*['"]([^'"]+)['"]""")
        private val MEDIAFIRE_REGEX = Regex("""href="(https://download\d+\.mediafire\.com/[^"]+)"""")
    }
}
