package eu.kanade.tachiyomi.extension.zh.bilimanga

import android.graphics.BitmapFactory
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.addCookie
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.SMangaUpdate
import keiyoushi.utils.MarkdownDescription
import keiyoushi.utils.asJsoup
import keiyoushi.utils.escapeMarkdown
import keiyoushi.utils.firstInstance
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.selectLast
import keiyoushi.utils.tryParseDate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonElement
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.floor
import kotlin.time.Duration.Companion.seconds

@Source
abstract class BiliManga :
    KeiSource(),
    ConfigurableSource {
    private val preferences by getPreferencesLazy()
    private val jieqiJsCache = ConcurrentHashMap<String, JieqiParams>()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        preferencesInternal(screen.context).forEach(screen::addPreference)
    }

    override fun OkHttpClient.Builder.configureClient() = apply {
        addNetworkInterceptor(ChapterInterceptor())
        addCookie("night" to "1")
        rateLimit(10, 10.seconds) { it.host == baseUrl.toHttpUrl().host && it.pathSegments.first() != "files" }
    }

    override fun Headers.Builder.configureHeaders() = apply {
        add("Accept-Language", "zh")
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        val path = preferences.getString(PREF_POPULAR_MANGA_DISPLAY, "/top/weekvisit/%d.html")!!.format(page)
        return parseMangasPage(client.get(baseUrl + path, Fetch.DOCUMENT).asJsoup())
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = parseMangasPage(client.get("$baseUrl/top/lastupdate/$page.html", Fetch.DOCUMENT).asJsoup())

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || !MANGA_ID_REGEX.matches(url.encodedPath)) return null
        return parseManga(client.get(url, Fetch.DOCUMENT).asJsoup())
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val document = if (query.isNotBlank()) {
            searchDocument(baseUrl.toHttpUrl().newBuilder().addPathSegment("search").addPathSegment("${query}_$page.html").build())
        } else {
            val path = listOf(
                filters.firstInstance<SortFilter>().value,
                filters.firstInstance<ThemeFilter>().value,
                filters.firstInstance<StatusFilter>().value,
                filters.firstInstance<AnimeFilter>().value,
                filters.firstInstance<RegionFilter>().value,
                filters.firstInstance<TypeFilter>().value,
                filters.firstInstance<TimeFilter>().value,
                filters.firstInstance<NovelFilter>().value,
                page.toString(),
                "0",
                filters.firstInstance<YearFilter>().value,
                filters.firstInstance<AwardFilter>().value,
            ).joinToString("_")
            client.get(baseUrl.toHttpUrl().newBuilder().addPathSegment("filter").addPathSegment("$path.html").build(), Fetch.DOCUMENT).asJsoup()
        }
        if (MANGA_ID_REGEX.containsMatchIn(document.location())) {
            return MangasPage(listOf(parseManga(document)), false)
        }
        return parseMangasPage(document)
    }

    private suspend fun searchDocument(url: HttpUrl): Document {
        var document = client.get(url, Fetch.DOCUMENT).asJsoup()
        val solveCaptcha = preferences.getBoolean(PREF_SOLVE_CAPTCHA, false)
        if (solveCaptcha) {
            repeat(3) {
                val form = document.selectFirst(CAPTCHA_FORM) ?: return document
                val image = form.selectFirst("img")!!.absUrl("src")
                val bitmap = client.get(image, Fetch.IMAGE.from(document.location())).use { BitmapFactory.decodeStream(it.body.byteStream()) }
                    ?: throw Exception(CAPTCHA_UNSOLVED)
                val code = solveSearchCaptcha(bitmap).also { bitmap.recycle() }
                val body = FormBody.Builder().apply {
                    form.select("input[type=hidden]").forEach { add(it.attr("name"), it.attr("value")) }
                    add("search_code", code)
                }.build()
                document = client.post(form.absUrl("action"), Fetch.DOCUMENT.from(document.location()), body).asJsoup()
            }
        }
        if (document.selectFirst(CAPTCHA_FORM) != null) {
            if (solveCaptcha) throw Exception(CAPTCHA_UNSOLVED)
            throw Exception("請在 WebView 中搜尋一次並輸入驗證碼，或在擴充功能設定中開啟「自動輸入搜尋驗證碼」")
        }
        return document
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ) = coroutineScope {
        val asyncManga = if (fetchDetails) {
            async { parseManga(client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()) }
        } else {
            CompletableDeferred(manga)
        }

        val asyncChapters = if (fetchChapters) {
            async { parseChapters(client.get("$baseUrl/read/${manga.id}/catalog", Fetch.DOCUMENT).asJsoup()) }
        } else {
            CompletableDeferred(chapters)
        }

        SMangaUpdate(asyncManga.await(), asyncChapters.await())
    }

    override val supportsRelatedMangas = true

    override suspend fun fetchRelatedMangaList(manga: SManga): List<SManga> {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        return document.selectLast("#book-friend-list-container")?.select(".module-slide-a")?.map {
            SManga.create().apply {
                setUrlWithoutDomain(it.absUrl("href"))
                title = it.selectFirst(".module-slide-caption")!!.text()
                thumbnail_url = it.selectFirst(".module-slide-img")?.absUrl("data-src")
            }
        }.orEmpty()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = getChapterUrl(chapter)
        val (finalUrl, html) = client.get(chapterUrl, Fetch.DOCUMENT).use { response ->
            response.request.url.toString() to response.body.string()
        }
        val document = Jsoup.parse(html, finalUrl)
        val images = document.select("#acontentz img.imagecontent").ifEmpty {
            document.select(".imagecontent")
        }
        check(images.isNotEmpty()) {
            document.selectFirst("#acontentz")?.let {
                if ("電腦端" in it.text() || "桌面" in it.text()) {
                    "不支持電腦端查看，請在高級設置中更換移動端UA標識"
                } else {
                    "漫畫可能已下架或需要足夠的權限"
                }
            } ?: "章节鏈接错误"
        }

        val orderedUrls = extractOrderedImageUrls(document, html, finalUrl, images)
        return orderedUrls.mapIndexed { index, imageUrl -> Page(index, imageUrl = imageUrl) }
    }

    private suspend fun extractOrderedImageUrls(
        document: Document,
        html: String,
        chapterUrl: String,
        images: Elements,
    ): List<String> {
        val chapterId = CHAPTER_ID_REGEX.find(html)?.groupValues?.get(1)?.toLongOrNull()
            ?: CHAPTER_URL_ID_REGEX.find(chapterUrl)?.groupValues?.get(1)?.toLongOrNull()

        val hasDataK = images.any { tag ->
            tag.attributes().any { it.key.startsWith("data-k") }
        }

        val orderedUrls = mutableListOf<String>()
        val seenUrls = HashSet<String>()

        fun addTagImage(tag: Element) {
            val url = pickImageUrl(tag) ?: return
            if (seenUrls.add(url)) {
                orderedUrls.add(url)
            }
        }

        if (hasDataK) {
            val total = images.size
            val realCount = if (total <= 40) (total + 1) / 2 else total - 20
            val paramsList = resolveJieqiParamsList(document, html, chapterUrl)

            if (chapterId != null) {
                for (params in paramsList) {
                    val seed = chapterId * params.seedMult + params.seedAdd
                    val hashToIdx = HashMap<String, Int>(realCount)
                    for (idx in 0 until realCount) {
                        hashToIdx["data-k${jieqiHash(seed, idx, params)}"] = idx
                    }

                    val orderedReal = arrayOfNulls<String>(realCount)
                    var matchedHits = 0
                    for (tag in images) {
                        for (attr in tag.attributes()) {
                            val idx = hashToIdx[attr.key]
                            if (idx != null) {
                                val picked = pickImageUrl(tag)
                                if (picked != null) {
                                    orderedReal[idx] = picked
                                    matchedHits++
                                }
                                break
                            }
                        }
                    }

                    if (matchedHits >= maxOf(1, realCount / 2)) {
                        for (url in orderedReal) {
                            if (url != null && seenUrls.add(url)) {
                                orderedUrls.add(url)
                            }
                        }
                        break
                    }
                }
            }

            if (orderedUrls.isEmpty()) {
                val styleText = document.select("style").joinToString("\n") { it.data() }
                for (tag in images) {
                    val isDecoy = tag.attributes().any { it.key.startsWith("data-k") && it.key in styleText }
                    if (!isDecoy) {
                        addTagImage(tag)
                    }
                }
            }
        } else if (chapterId != null && images.size > 5) {
            val params = resolveJieqiParamsList(document, html, chapterUrl).first()
            val startIdx = minOf(params.startIdx, images.size)
            val seed = chapterId * params.seedMult + params.seedAdd
            val perm = (startIdx until images.size).toMutableList()
            var state = seed
            for (i in perm.lastIndex downTo 1) {
                state = (state * params.lcgA + params.lcgC) % params.lcgM
                val j = floor((state.toDouble() / params.lcgM.toDouble()) * (i + 1)).toInt()
                val tmp = perm[i]
                perm[i] = perm[j]
                perm[j] = tmp
            }

            val restored = arrayOfNulls<Element>(perm.size)
            for (i in perm.indices) {
                restored[perm[i] - startIdx] = images[i + startIdx]
            }

            for (i in 0 until startIdx) {
                addTagImage(images[i])
            }
            for (tag in restored) {
                if (tag != null) {
                    addTagImage(tag)
                }
            }
        }

        if (orderedUrls.isEmpty()) {
            for (tag in images) {
                addTagImage(tag)
            }
        }

        return orderedUrls
    }

    private fun pickImageUrl(tag: Element): String? {
        for (attr in IMAGE_ATTR_CANDIDATES) {
            val raw = tag.attr(attr).trim()
            if (raw.isNotEmpty() && !raw.startsWith("data:") && !raw.startsWith("javascript:")) {
                val abs = tag.absUrl(attr)
                if (abs.startsWith("http://") || abs.startsWith("https://")) {
                    return abs
                }
            }
        }
        return null
    }

    private suspend fun resolveJieqiParamsList(
        document: Document,
        html: String,
        chapterUrl: String,
    ): List<JieqiParams> {
        val results = mutableListOf<JieqiParams>()
        try {
            val jsUrl = document.selectFirst("script[src*=chapterlog.js]")?.absUrl("src")?.takeIf { it.isNotBlank() }
                ?: CHAPTERLOG_JS_REGEX.find(html)?.value

            if (!jsUrl.isNullOrBlank()) {
                val cached = jieqiJsCache[jsUrl]
                if (cached != null) {
                    results.add(cached)
                } else {
                    val jsText = client.get(jsUrl, Fetch.DOCUMENT.from(chapterUrl)).use { it.body.string() }
                    val parsed = extractJieqiParamsFromJs(jsText)
                    if (parsed != null) {
                        jieqiJsCache[jsUrl] = parsed
                        results.add(parsed)
                    }
                }
            }
        } catch (_: Exception) {
        }

        results.addAll(KNOWN_JIEQI_PRESETS)
        return results
    }

    private fun extractJieqiParamsFromJs(jsText: String): JieqiParams? {
        val mHash = JS_HASH_REGEX.find(jsText) ?: return null
        val mSeed = JS_SEED_REGEX.find(jsText) ?: return null
        val mLcg = JS_LCG_REGEX.find(jsText) ?: return null
        return try {
            JieqiParams(
                hashXorAdd = safeEvalArith(mHash.groupValues[2]),
                hashMul = safeEvalArith(mHash.groupValues[3]),
                hashShift = safeEvalArith(mHash.groupValues[4]),
                startIdx = safeEvalArith(mSeed.groupValues[2]).toInt(),
                seedMult = safeEvalArith(mSeed.groupValues[4]),
                seedAdd = safeEvalArith(mSeed.groupValues[5]),
                lcgA = safeEvalArith(mLcg.groupValues[2]),
                lcgC = safeEvalArith(mLcg.groupValues[3]),
                lcgM = safeEvalArith(mLcg.groupValues[4]),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun safeEvalArith(expr: String): Long {
        val s = expr.replace(WHITESPACE_REGEX, "")
        var pos = 0

        fun parseFactor(): Long {
            if (pos < s.length && s[pos] == '+') {
                pos++
                return parseFactor()
            }
            if (pos < s.length && s[pos] == '-') {
                pos++
                return -parseFactor()
            }
            if (pos < s.length && s[pos] == '(') {
                pos++
                val v = parseExpr()
                if (pos < s.length && s[pos] == ')') {
                    pos++
                }
                return v
            }
            val match = ARITH_NUM_REGEX.find(s.substring(pos))
                ?: throw IllegalArgumentException("Unexpected token at $pos in $s")
            val token = match.value
            pos += token.length
            return if (token.startsWith("0x", ignoreCase = true)) {
                token.substring(2).toLong(16)
            } else {
                token.toLong(10)
            }
        }

        fun parseTerm(): Long {
            var value = parseFactor()
            while (pos < s.length && s[pos] == '*') {
                pos++
                value *= parseFactor()
            }
            return value
        }

        fun parseExpr(): Long {
            var value = parseTerm()
            while (pos < s.length && (s[pos] == '+' || s[pos] == '-')) {
                val op = s[pos++]
                val rhs = parseTerm()
                value = if (op == '+') value + rhs else value - rhs
            }
            return value
        }

        // Kotlin 區域函式相互呼叫需先宣告或改用成員/輔助物件；此處透過遞迴物件包裝避免前向參照問題
        val parser = object {
            fun expr(): Long {
                var value = term()
                while (pos < s.length && (s[pos] == '+' || s[pos] == '-')) {
                    val op = s[pos++]
                    val rhs = term()
                    value = if (op == '+') value + rhs else value - rhs
                }
                return value
            }

            fun term(): Long {
                var value = factor()
                while (pos < s.length && s[pos] == '*') {
                    pos++
                    value *= factor()
                }
                return value
            }

            fun factor(): Long {
                if (pos < s.length && s[pos] == '+') {
                    pos++
                    return factor()
                }
                if (pos < s.length && s[pos] == '-') {
                    pos++
                    return -factor()
                }
                if (pos < s.length && s[pos] == '(') {
                    pos++
                    val v = expr()
                    if (pos < s.length && s[pos] == ')') {
                        pos++
                    }
                    return v
                }
                val match = ARITH_NUM_REGEX.find(s.substring(pos))
                    ?: throw IllegalArgumentException("Unexpected token at $pos in $s")
                val token = match.value
                pos += token.length
                return if (token.startsWith("0x", ignoreCase = true)) {
                    token.substring(2).toLong(16)
                } else {
                    token.toLong(10)
                }
            }
        }

        val res = parser.expr()
        require(pos == s.length) { "Trailing characters at $pos in $s" }
        return res
    }

    private fun jieqiHash(seed: Long, idx: Int, params: JieqiParams): Long {
        val xored = seed xor (idx.toLong() + params.hashXorAdd)
        val hDouble = xored.toDouble() * params.hashMul.toDouble()
        val h = (hDouble % 4294967296.0).toLong() and 0xFFFFFFFFL
        return (h xor (h ushr params.hashShift.toInt())) and 0xFFFFFFFFL
    }

    override fun getFilterList(data: JsonElement?) = buildFilterList()

    private val SManga.id get() = MANGA_ID_REGEX.find(url)!!.groupValues[1]

    private fun parseMangasPage(document: Document): MangasPage {
        val mangas = document.select(".book-layout").map {
            SManga.create().apply {
                setUrlWithoutDomain(it.absUrl("href"))
                val image = it.selectFirst("img")!!
                thumbnail_url = image.absUrl("data-src")
                title = image.attr("alt")
            }
        }
        val hasNextPage = when (document.location().toHttpUrl().pathSegments.first()) {
            "filter" -> {
                val total = document.selectFirst("#pagelink > .last")?.text()?.toInt()
                val current = document.selectFirst("#pagelink > strong")?.text()?.toInt()
                total != null && current != null && current < total
            }

            "search" -> {
                val match = document.selectFirst("#pagelink > span")?.text()?.let(PAGE_REGEX::find)
                match != null && match.groupValues[1].toInt() < match.groupValues[2].toInt()
            }

            else -> mangas.size == 50
        }
        return MangasPage(mangas, hasNextPage)
    }

    private fun parseManga(document: Document) = SManga.create().apply {
        document.selectFirst(".aui-ver-form")?.let { throw Exception(it.text()) }
        val (main, extra) = document.select(".book-meta em").map(Element::text).partition(META_REGEX::containsMatchIn)
        setUrlWithoutDomain(document.location())
        title = document.selectFirst(".book-title")!!.text()
        thumbnail_url = document.selectFirst(".book-cover")?.absUrl("src")
        description = buildDescription(document)
        artist = document.selectFirst(".authorname")?.text()
        author = document.selectFirst(".illname")?.text() ?: artist
        status = when (main.lastOrNull()) {
            "連載中" -> SManga.ONGOING
            "已完結" -> SManga.COMPLETED
            else -> SManga.UNKNOWN
        }
        genre = (document.select(".tag-small").map(Element::text) + extra).joinToString()
        initialized = true
    }

    private fun buildDescription(document: Document): String? {
        val sections = preferences.getStringSet(PREF_DESCRIPTION, DEFAULT_SET)!!
        return MarkdownDescription.Builder().apply {
            if ("A" in sections) {
                markdown(document.selectFirst(".notice")?.formatText("\n")?.escapeMarkdown()?.let { "> $it" })
            }
            description(document.selectFirst("#bookSummary > content")?.formatText("\n\n"))
            if ("B" in sections) {
                field("别名", document.selectFirst(".backupname")?.text())
            }
            if ("C" in sections) {
                val novel = document.select(".book-detail-btn .btn-group-cell > a").find { it.text() == "輕小說" }
                    ?.absUrl("href")?.toHttpUrl()?.query
                if (novel != null) links(listOf("跳轉至「哔哩轻小说」上的同名小說" to "https://www.bilinovel.com/novel/$novel.html"), "輕小說")
            }
        }.build()
    }

    private fun parseChapters(document: Document): List<SChapter> {
        val title = document.selectFirst(".book-title")!!.text()
        val volumes = document.select(".catalog-volume")
        val chapters = if (volumes.isEmpty()) {
            document.select(".chapter-li-a").toChapters()
        } else {
            volumes.flatMap {
                val bar = it.selectFirst(".chapter-bar")!!.text().substring(title.length + 1)
                val volume = if (bar.first().isDigit()) "Vol.$bar" else bar.toHalfWidthDigits()
                it.select(".chapter-li-a").toChapters(volume)
            }
        }.reversed()
        val updated = DATE_REGEX.find(document.selectFirst(".chapter-sub-title")!!.text())?.value
        chapters.firstOrNull()?.date_upload = DATE_FORMAT.tryParseDate(updated)
        return chapters
    }

    private fun Elements.toChapters(volume: String? = null) = mapIndexed { index, element ->
        SChapter.create().apply {
            name = element.text().toHalfWidthDigits()
            scanlator = volume
            val url = element.absUrl("href").takeUnless("javascript:cid(1)"::equals)
            setUrlWithoutDomain(url ?: neighbourUrl(index, this@toChapters))
        }
    }

    // Hidden chapters are read from the next page of their neighbour
    private fun neighbourUrl(index: Int, elements: Elements) = when (index) {
        0 -> "${elements[1].attr("href")}#prev"
        else -> "${elements[index - 1].attr("href")}#next"
    }

    private fun Element.formatText(separator: String) = wholeText().replace(NEWLINE_REGEX, separator).trim()

    private fun String.toHalfWidthDigits() = map { if (it in '０'..'９') it - 65248 else it }.joinToString("")

    private data class JieqiParams(
        val hashXorAdd: Long,
        val hashMul: Long,
        val hashShift: Long,
        val startIdx: Int,
        val seedMult: Long,
        val seedAdd: Long,
        val lcgA: Long,
        val lcgC: Long,
        val lcgM: Long,
    )

    companion object {
        private val NEWLINE_REGEX = Regex("(?:\n\r\n)+")
        private val META_REGEX = Regex("收藏|推薦|連載中|已完結")
        private val DATE_REGEX = Regex("""\d{4}-\d{1,2}-\d{1,2}""")
        private val PAGE_REGEX = Regex("""第(\d+)/(\d+)页""")
        private val MANGA_ID_REGEX = Regex("""/detail/(\d+)\.html""")
        private val DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-M-d").withZone(ZoneId.of("Asia/Shanghai"))
        private const val CAPTCHA_FORM = "form:has(img[src*=checkcode.php])"
        private const val CAPTCHA_UNSOLVED = "無法自動識別搜尋驗證碼，請在 WebView 中搜尋一次並輸入驗證碼"

        private val CHAPTER_ID_REGEX = Regex("""chapterid\s*:\s*['"]?(\d+)['"]?""", RegexOption.IGNORE_CASE)
        private val CHAPTER_URL_ID_REGEX = Regex("""/read/\d+/(\d+)\.html""", RegexOption.IGNORE_CASE)
        private val CHAPTERLOG_JS_REGEX = Regex("""https?://[^"'\s]*chapterlog\.js[^"'\s]*""", RegexOption.IGNORE_CASE)
        private val JS_HASH_REGEX = Regex("""var (\w+)=\(\w+\^\w+\+(\([^()]+\)|[^()]+)\)\*\(([^()]+)\);return\(\1\^\1>>>([^()]+)\)>>>""")
        private val JS_SEED_REGEX = Regex(""",(\w+)=([^,]+),\w+=\[\],(\w+)=Number\(\w+\)\*(\([^()]+\)|[^+()]+)\+([^,;]+),\w+=\3;""")
        private val JS_LCG_REGEX = Regex("""(\w+)=\(\1\*(\([^()]+\)|[^+()]+)\+(\([^()]+\)|[^()]+)\)%([^;]+);var \w+=Math\[""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val ARITH_NUM_REGEX = Regex("""^(?:0x[0-9a-fA-F]+|\d+)""")

        private val IMAGE_ATTR_CANDIDATES = listOf(
            "data-original",
            "data-src",
            "data-lazy-src",
            "data-lazy",
            "data-url",
            "data-echo",
            "data-actualsrc",
            "src",
        )

        private val KNOWN_JIEQI_PRESETS = listOf(
            JieqiParams(
                hashXorAdd = 193L,
                hashMul = 2654435761L,
                hashShift = 16L,
                startIdx = 5,
                seedMult = 891L,
                seedAdd = 403L,
                lcgA = 9302L,
                lcgC = 49397L,
                lcgM = 233280L,
            ),
            JieqiParams(
                hashXorAdd = 193L,
                hashMul = 2654435761L,
                hashShift = 16L,
                startIdx = 5,
                seedMult = 395L,
                seedAdd = 242L,
                lcgA = 9302L,
                lcgC = 49397L,
                lcgM = 233280L,
            ),
        )
    }
}
