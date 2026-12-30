package eu.kanade.tachiyomi.animeextension.ar.anime3rb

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
import okhttp3.Headers
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import uy.kohesive.injekt.injectLazy

class Anime3rb : AnimeHttpSource() {

    override val name = "Anime3rb"
    override val baseUrl = "https://anime3rb.com"
    override val lang = "ar"
    override val supportsLatest = true

    private val json: Json by injectLazy()

    @Volatile
    private var cachedSitemap: List<SitemapEntry>? = null

    @Volatile
    private var sitemapFetchedAt: Long = 0L

    private data class SitemapEntry(
        val slug: String,
        val title: String,
        val url: String,
        val poster: String,
        val normTitle: String,
    )

    @Serializable
    private data class Vid3rbSource(
        val src: String = "",
        val label: String = "",
        val res: String = "",
        val premium: Boolean = false,
    )

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Accept-Language", "ar,en-US;q=0.9,en;q=0.8")

    private fun loadSitemap(): List<SitemapEntry> {
        val now = System.currentTimeMillis()
        val existing = cachedSitemap
        if (existing != null && now - sitemapFetchedAt < 6 * 3600_000L) {
            return existing
        }
        val resp = client.newCall(GET("$baseUrl/storage/sitemaps/titles_sitemap.xml", headers)).execute()
        val xml = resp.body.string()
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        val list = doc.select("url").mapNotNull { el ->
            val loc = el.selectFirst("loc")?.text()?.trim() ?: return@mapNotNull null
            val poster = el.selectFirst("image\\:loc")?.text()?.trim().orEmpty()
            val caption = el.selectFirst("image\\:caption")?.text()
                ?.replace("بوستر", "")
                ?.trim()
                ?: loc.trimEnd('/').substringAfterLast('/')
            val slug = loc.trimEnd('/').substringAfterLast('/')
            SitemapEntry(slug, caption, loc, poster, normalize(caption))
        }
        cachedSitemap = list
        sitemapFetchedAt = now
        return list
    }

    override fun popularAnimeRequest(page: Int): Request =
        GET("$baseUrl/titles/list?sort=views&page=$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val animes = doc.select("a[href*='/titles/']").mapNotNull { el ->
            val href = el.attr("abs:href")
            if (!href.contains("/titles/") || href.contains("/titles/list")) return@mapNotNull null
            val title = el.selectFirst("h2, h3, .title")?.text()?.trim()
                ?: el.attr("title").takeIf(String::isNotBlank)
                ?: return@mapNotNull null
            SAnime.create().apply {
                setUrlWithoutDomain(href)
                this.title = title
                thumbnail_url = el.selectFirst("img")?.attr("abs:src")
            }
        }.distinctBy { it.url }
        return AnimesPage(animes, animes.size >= 15)
    }

    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/titles/list?sort=latest&page=$page", headers)

    override fun latestUpdatesParse(response: Response): AnimesPage = popularAnimeParse(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request =
        GET("$baseUrl/storage/sitemaps/titles_sitemap.xml?q=$query", headers)

    override fun searchAnimeParse(response: Response): AnimesPage {
        val query = response.request.url.queryParameter("q").orEmpty()
        val qNorm = normalize(query)
        val entries = loadSitemap()
        val matched = entries
            .map { it to scoreTitle(it.normTitle, qNorm) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(30)
            .map { (e, _) ->
                SAnime.create().apply {
                    setUrlWithoutDomain(e.url)
                    title = e.title
                    thumbnail_url = e.poster
                }
            }
        return AnimesPage(matched, false)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val doc = response.asJsoup()
        return SAnime.create().apply {
            title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
            description = doc.selectFirst("p.leading-relaxed, meta[name=description]")?.let {
                it.text().ifBlank { it.attr("content") }
            }
            thumbnail_url = doc.selectFirst("meta[property='og:image']")?.attr("content")
            genre = doc.select("a[href*='/genre/']").joinToString { it.text().trim() }
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val doc = response.asJsoup()
        val slug = response.request.url.encodedPath.trimEnd('/').substringAfterLast('/')
        return doc.select("a[href*='/episode/$slug/']").mapNotNull { el ->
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
        val html = response.body.string()
        val epUrl = response.request.url.toString()
        val playerMatch = PLAYER_REGEX.find(html) ?: return emptyList()
        val playerUrl = playerMatch.groupValues[1]
            .replace("&amp;", "&")
            .replace("\\/", "/")

        val playerHtml = client.newCall(
            GET(playerUrl, headersBuilder().set("Referer", epUrl).build()),
        ).execute().body.string()

        val vsMatch = VIDEO_SOURCES_REGEX.find(playerHtml) ?: return emptyList()
        val sources = json.decodeFromString<List<Vid3rbSource>>(vsMatch.groupValues[1])
        val videoHeaders = headersBuilder().set("Referer", "https://video.vid3rb.com/").build()

        return sources
            .filter { !it.premium && it.src.isNotBlank() }
            .map { s ->
                val url = s.src.replace("\\/", "/")
                val quality = s.label.ifBlank { "${s.res}p" }
                Video(url, "Anime3rb - $quality", url, videoHeaders)
            }
    }

    private fun normalize(input: String): String =
        input.lowercase().replace(Regex("[\\p{Punct}\\s]+"), " ").trim()

    private fun scoreTitle(titleNorm: String, queryNorm: String): Int {
        if (queryNorm.isBlank()) return 0
        val words = titleNorm.split(" ")
        var score = 0
        for (q in queryNorm.split(" ")) {
            if (q.isEmpty()) continue
            if (titleNorm.contains(q)) score += 10
            for (w in words) {
                when {
                    w == q -> score += 8
                    w.startsWith(q) || q.startsWith(w) -> score += 5
                    w.contains(q) || q.contains(w) -> score += 2
                }
            }
        }
        return score
    }

    companion object {
        private val PLAYER_REGEX = Regex("""video_url&quot;:&quot;([^&]+(?:&amp;[^&]+)*)&quot;""")
        private val VIDEO_SOURCES_REGEX = Regex("""var video_sources\s*=\s*(\[[^\]]+\])\s*;""")
    }
}
