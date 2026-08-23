package eu.kanade.tachiyomi.extension.zh.hipmh

import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

@Source
abstract class Hipmh : HttpSource() {

    override val supportsLatest = true

    private val apiBaseUrl = "https://hipapi1.s3file.top"
    private val coverBaseUrl = "https://cover.s3imgs.top"
    private val readerBaseUrl = "https://reader.hipmh.top"

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    override fun headersBuilder() = super.headersBuilder()
        .add("User-Agent", userAgent)

    // ================================ Manga list ================================

    override fun popularMangaRequest(page: Int): Request = GET("$baseUrl/popularity?page=$page", headers)

    override fun popularMangaParse(response: Response): MangasPage = parseMangaListPage(response)

    override fun latestUpdatesRequest(page: Int): Request = GET("$baseUrl/new-releases?page=$page", headers)

    override fun latestUpdatesParse(response: Response): MangasPage = parseMangaListPage(response)

    private fun parseMangaListPage(response: Response): MangasPage {
        val doc = response.asJsoup()
        val mangas = doc.select("a.manga-card-link").map { el ->
            SManga.create().apply {
                url = el.attr("href")
                title = el.selectFirst("h3.manga-card-title")?.text()?.trim().orEmpty()
                    .ifBlank { el.attr("aria-label") }
                thumbnail_url = el.selectFirst("img.manga-card-image")?.absUrl("src")
            }
        }
        val next = doc.selectFirst("a.pagination-next")
        val hasNext = mangas.isNotEmpty() && next != null && next.attr("aria-disabled") != "true"
        return MangasPage(mangas, hasNext)
    }

    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val jsonHeaders = headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .build()

        if (query.isBlank()) {
            // Browse mode driven by the filter list: category/genre + sort,
            // e.g. /category/cn?sort=updated or /genre/xi-tong?sort=popular.
            val url = apiBaseUrl.toHttpUrl().newBuilder()
                .addPathSegment("v1")
                .addPathSegment("mangas")
            filters.filterIsInstance<CategoryFilter>().firstOrNull()?.let { f ->
                f.param()?.let { (k, v) -> url.addQueryParameter(k, v) }
            }
            val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.value() ?: "updated"
            url.addQueryParameter("sort", sort)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("per_page", "18")
            return GET(url.build(), jsonHeaders)
        }

        val url = apiBaseUrl.toHttpUrl().newBuilder()
            .addPathSegment("v1")
            .addPathSegment("search")
            .addQueryParameter("q", query)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("page_size", "24")
            .build()
        return GET(url, jsonHeaders)
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val body = response.body.string()
        if (!body.trimStart().startsWith("{")) return parseMangaListPage(response)
        val json = JSONObject(body)
        if (json.optInt("code") != 200) throw Exception("接口返回错误：${json.optString("message")}")
        val data = json.getJSONObject("data")
        val isSearch = response.request.url.encodedPath.endsWith("/search")
        val list = when {
            isSearch -> data.optJSONArray("data") ?: JSONArray()
            else -> data.optJSONArray("items") ?: JSONArray()
        }
        val totalPages = data.optInt("total_pages", 1)
        val page = response.request.url.queryParameter("page")?.toIntOrNull() ?: 1
        val mangas = List(list.length()) { i ->
            if (isSearch) list.getJSONObject(i).toSearchSManga() else list.getJSONObject(i).toBrowseSManga()
        }
        return MangasPage(mangas, page < totalPages)
    }

    private fun JSONObject.toSearchSManga(): SManga = SManga.create().apply {
        url = "/works/${optString("id")}"
        title = optString("title")
        thumbnail_url = optString("vertical_image_url").takeIf { it.isNotBlank() }
            ?.let { coverBaseUrl + it }
        description = optString("description")
        author = optJSONArray("authors")?.let { arr ->
            List(arr.length()) { i -> arr.getJSONObject(i).optString("name") }
                .filter { it.isNotBlank() }
                .joinToString(", ")
        }
        genre = optJSONArray("genres")?.let { arr ->
            List(arr.length()) { i -> arr.getJSONObject(i).optString("name") }
                .filter { it.isNotBlank() }
                .joinToString(", ")
        }
        status = when (optString("status")) {
            "completed" -> SManga.COMPLETED
            "ongoing" -> SManga.ONGOING
            else -> SManga.UNKNOWN
        }
    }

    private fun JSONObject.toBrowseSManga(): SManga = SManga.create().apply {
        url = "/works/${optString("mid")}"
        title = optString("title")
        thumbnail_url = optString("vertical_image_url").takeIf { it.isNotBlank() }
            ?.let { coverBaseUrl + it }
        author = optJSONArray("author_names")?.let { arr ->
            List(arr.length()) { i -> arr.optString(i) }
                .filter { it.isNotBlank() }
                .joinToString(", ")
        }
        genre = optJSONArray("genres")?.let { arr ->
            List(arr.length()) { i -> arr.optString(i) }
                .filter { it.isNotBlank() }
                .joinToString(", ")
        }
    }

    // ================================ Manga details ================================

    override fun mangaDetailsRequest(manga: SManga): Request = GET("$baseUrl${manga.url}", headers)

    override fun mangaDetailsParse(response: Response): SManga {
        val doc = response.asJsoup()
        val manga = SManga.create()

        manga.url = response.request.url.encodedPath
        manga.title = doc.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { doc.select("meta[property='og:title']").attr("content").substringBeforeLast(" - ") }

        // The chapters config carries the canonical full-size cover URL.
        doc.selectFirst("#chapters-config")?.attr("data-cover")?.takeIf { it.isNotBlank() }?.let {
            manga.thumbnail_url = it
        } ?: run {
            doc.selectFirst("meta[property='og:image']")?.attr("content")?.takeIf { it.isNotBlank() }?.let {
                manga.thumbnail_url = if (it.startsWith("http")) it else coverBaseUrl + it
            }
        }

        manga.description = doc.select("meta[property='og:description']").attr("content")

        val genres = doc.select("a[href^='/genre/']").map { it.text().trim() }.filter { it.isNotBlank() }
        if (genres.isNotEmpty()) manga.genre = genres.joinToString(", ")

        manga.status = when {
            doc.selectFirst("a[href='/completed']") != null -> SManga.COMPLETED
            doc.selectFirst("a[href='/ongoing']") != null -> SManga.ONGOING
            else -> SManga.UNKNOWN
        }
        return manga
    }

    // ================================ Chapters ================================

    override fun chapterListRequest(manga: SManga): Request = mangaDetailsRequest(manga)

    override fun chapterListParse(response: Response): List<SChapter> {
        val doc = response.asJsoup()
        val mid = doc.selectFirst("#chapters-config")?.attr("data-mid")
            ?.takeIf { it.isNotBlank() }
            ?: throw Exception("未找到章节配置（mid）")

        val chapters = mutableListOf<SChapter>()
        var page = 1
        while (true) {
            val apiPageUrl = apiBaseUrl.toHttpUrl().newBuilder()
                .addPathSegment("v1")
                .addPathSegment("manga")
                .addPathSegment("chapters")
                .addQueryParameter("mid", mid)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("per_page", "100")
                .addQueryParameter("order", "desc")
                .build()
            val reqHeaders = headers.newBuilder()
                .set("Accept", "application/json, text/plain, */*")
                .build()
            val body = client.newCall(GET(apiPageUrl, reqHeaders)).execute().use { resp ->
                resp.body.string()
            }
            val json = JSONObject(body)
            if (json.optInt("code") != 200) throw Exception("章节接口返回错误：${json.optString("message")}")
            val data = json.getJSONObject("data")
            val items = data.optJSONArray("items") ?: JSONArray()
            if (items.length() == 0) break
            for (i in 0 until items.length()) {
                val ch = items.getJSONObject(i)
                val number = ch.optString("chapter_number").toFloatOrNull()
                chapters += SChapter.create().apply {
                    url = "/chapter/${ch.optString("hid")}"
                    name = ch.optString("title").ifBlank { "第 ${number?.toInt() ?: i + 1} 话" }
                    chapter_number = number ?: 0f
                    date_upload = runCatching {
                        java.time.Instant.parse(ch.optString("updated_at")).toEpochMilli()
                    }.getOrDefault(0L)
                }
            }
            val totalPages = data.optInt("total_pages", page)
            if (page >= totalPages) break
            page++
        }
        return chapters
    }

    // ================================ Pages ================================

    override fun pageListRequest(chapter: SChapter): Request = GET("$readerBaseUrl${chapter.url}", headers)

    override fun pageListParse(response: Response): List<Page> {
        val doc = response.asJsoup()
        val content = doc.selectFirst("#chapcontent")
            ?: throw Exception("阅读页内容未找到（可能被站点拦截）")
        val apiHid = content.attr("data-api-hid")
        require(apiHid.isNotBlank()) { "未找到章节图片标识" }
        val imgBase = content.attr("data-chapter-img-base-line1")
            .ifBlank { content.attr("data-chapter-img-base-line2") }
            .ifBlank { content.attr("data-chapter-img-base") }

        val url = apiBaseUrl.toHttpUrl().newBuilder()
            .addPathSegment("v2")
            .addPathSegment("chapter")
            .addQueryParameter("hid", apiHid)
            .build()
        val reqHeaders = headers.newBuilder()
            .set("Accept", "application/json, text/plain, */*")
            .build()
        val body = client.newCall(GET(url, reqHeaders)).execute().use { resp ->
            resp.body.string()
        }
        val json = JSONObject(body)
        if (json.optInt("code") != 200) throw Exception("图片接口返回错误：${json.optString("message")}")
        val payload = json.getJSONObject("data").optString("images")
        val images = HipmhImagesDecoder.decode(payload)
        return images.mapIndexed { index, path -> Page(index, imageUrl = imgBase + path) }
    }

    override fun imageUrlParse(response: Response): String = ""

    // ================================ Filters ================================

    override fun getFilterList(): FilterList = FilterList(
        Filter.Header("分类筛选（空关键词时生效）"),
        CategoryFilter(),
        SortFilter(),
    )

    /**
     * 对应站点的 /category/{cn|ko|jp} 与 /genre/{slug}?sort=... 页面。
     * API 参数：/v1/mangas?category={id}|genre={id}&sort=updated|popular
     */
    private class CategoryFilter :
        Filter.Select<String>(
            "分类",
            arrayOf(
                "全部",
                "国漫",
                "韩漫",
                "日漫",
                "武侠",
                "玄幻",
                "系统",
                "冒险",
                "异能",
                "剧情",
                "宫斗",
                "逆袭",
                "重生",
                "穿越",
                "大女主",
                "动作",
                "复仇",
            ),
        ) {
        fun param(): Pair<String, String>? = when (state) {
            1 -> "category" to "2"
            2 -> "category" to "1"
            3 -> "category" to "3"
            4 -> "genre" to "39" // wu-xia 武侠
            5 -> "genre" to "27" // xuan-huan 玄幻
            6 -> "genre" to "67" // xi-tong 系统
            7 -> "genre" to "38" // mao-xian 冒险
            8 -> "genre" to "51" // yi-neng 异能
            9 -> "genre" to "3" // ju-qing 剧情
            10 -> "genre" to "44" // gong-dou 宫斗
            11 -> "genre" to "32" // ni-xi 逆袭
            12 -> "genre" to "46" // chong-sheng 重生
            13 -> "genre" to "20" // chuan-yue 穿越
            14 -> "genre" to "30" // da-nv-zhu 大女主
            15 -> "genre" to "40" // dong-zuo 动作
            16 -> "genre" to "31" // fu-chou 复仇
            else -> null // 全部
        }
    }

    private class SortFilter :
        Filter.Select<String>(
            "排序",
            arrayOf("最近更新", "最热门"),
        ) {
        fun value(): String = if (state == 1) "popular" else "updated"
    }
}
