package tachiyomi.source.js

import android.content.Context
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A Venera JavaScript comic source presented as a Mihon [HttpSource], so the
 * existing browse, library, reader and download flows work unchanged.
 *
 * The Venera comic id is stored in [SManga.url]; chapter urls encode both the
 * comic id and the episode id as JSON, since `loadEp` needs both.
 */
class VeneraJsSource(
    val info: InstalledJsSource,
    private val context: Context,
    private val networkHelper: NetworkHelper,
    private val scriptFile: File,
) : HttpSource() {

    override val name: String = info.name

    @Suppress("DEPRECATION")
    override val lang: String = info.language

    override val baseUrl: String = "https://example.invalid"

    override val supportsLatest: Boolean = true

    override val id: Long by lazy { generateId("venera:${info.key}", lang, 1) }

    @Volatile
    private var runtimeInstance: VeneraRuntime? = null

    private val runtime: VeneraRuntime
        get() = runtimeInstance ?: synchronized(this) {
            runtimeInstance ?: VeneraRuntime(
                context,
                networkHelper,
                info.key,
                scriptFile.readText(),
            ).also { runtimeInstance = it }
        }

    /** Per-image request configuration from the source's `onImageLoad`. */
    private val imageConfigs = ConcurrentHashMap<String, ImageConfig>()

    private data class ImageConfig(
        val method: String?,
        val headers: Map<String, String>,
        val data: String?,
    )

    fun close() {
        runtimeInstance?.close()
        runtimeInstance = null
    }

    override suspend fun getPopularManga(page: Int): MangasPage {
        return explorePage(page)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        return explorePage(page)
    }

    private suspend fun explorePage(page: Int): MangasPage {
        val result = runtime.explore(page)
        return MangasPage(
            mangas = result.comics(),
            hasNextPage = result["hasNextPage"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    override suspend fun getSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage {
        val result = runtime.search(query, page)
        return MangasPage(
            mangas = result.comics(),
            hasNextPage = result["hasNextPage"]?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val comicId = manga.url
        val details = runtime.loadInfo(comicId)

        val updatedManga = manga.copy().apply {
            title = details.string("title")?.takeIf { it.isNotBlank() } ?: manga.title
            thumbnail_url = details.string("cover") ?: manga.thumbnail_url
            description = details.string("description") ?: manga.description
            author = details.string("uploader") ?: manga.author
            genres = details.stringList("tags").ifEmpty { manga.genres }
            initialized = true
        }

        val updatedChapters = details.chapters(comicId)
        val related = details.comics("recommend")

        return SMangaUpdate(updatedManga, updatedChapters, related)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val (comicId, epId) = decodeChapterUrl(chapter.url)
        val result = runtime.loadEp(comicId, epId)
        val pages = (result["pages"] as? JsonArray) ?: return emptyList()
        return pages.map { element ->
            val page = element.jsonObject
            val imageUrl = page.string("url") ?: ""
            val headers = (page["headers"] as? JsonObject)
                ?.mapValues { it.value.jsonPrimitive.contentOrNull ?: "" }
                ?: emptyMap()
            imageConfigs[imageUrl] = ImageConfig(
                method = page.string("method"),
                headers = headers,
                data = page.string("data"),
            )
            Page(url = imageUrl, imageUrl = imageUrl)
        }
    }

    override fun imageRequest(page: Page): Request {
        val imageUrl = page.imageUrl ?: page.url
        val config = imageConfigs[imageUrl]
            ?: return GET(imageUrl, headers)
        val headerBuilder = Headers.Builder()
        for ((name, value) in headers) {
            headerBuilder.add(name, value)
        }
        for ((name, value) in config.headers) {
            headerBuilder[name] = value
        }
        val builder = Request.Builder().url(imageUrl).headers(headerBuilder.build())
        val method = config.method?.uppercase()
        if (method != null && method != "GET") {
            val body = (config.data ?: "").toRequestBody(
                config.headers["Content-Type"]?.toMediaTypeOrNull(),
            )
            builder.method(method, body)
        }
        return builder.build()
    }

    suspend fun meta(): JsonObject = runtime.meta()

    suspend fun login(account: String, password: String): JsonObject =
        runtime.login(account, password)

    suspend fun logout(): JsonObject = runtime.logout()

    private fun JsonObject.comics(key: String = "comics"): List<SManga> {
        val comics = this[key] as? JsonArray ?: return emptyList()
        return comics.map { element ->
            val comic = element.jsonObject
            SManga.create().apply {
                url = comic.string("id") ?: ""
                title = comic.string("title") ?: ""
                thumbnail_url = comic.string("cover")
                description = comic.string("description")
                genres = comic.stringList("tags")
                comic["stars"]?.jsonPrimitive?.doubleOrNull?.let { stars ->
                    rating = SManga.Rating((stars * 20).toInt().coerceIn(0, 100))
                }
            }
        }.filter { it.url.isNotBlank() && it.title.isNotBlank() }
    }

    private fun JsonObject.chapters(comicId: String): List<SChapter> {
        val chapters = this["chapters"] as? JsonArray ?: return emptyList()
        val parsed = chapters.map { element ->
            val chapter = element.jsonObject
            val epId = chapter.string("id") ?: ""
            val title = chapter.string("title") ?: epId
            val group = chapter.string("group")
            SChapter.create().apply {
                url = encodeChapterUrl(comicId, epId)
                name = if (group.isNullOrBlank()) title else "$group - $title"
                chapter_number = parseChapterNumber(title)
                number = chapter_number.takeIf { it >= 0 }?.let {
                    if (it % 1f == 0f) it.toInt().toString() else it.toString()
                }
                scanlators = listOfNotNull(group?.takeIf { it.isNotBlank() })
            }
        }
        // Mihon expects chapters newest first, while Venera sources list
        // them oldest first (the order Venera's own reader shows). Reverse
        // the source order instead of sorting by number, so grouped and
        // special chapters keep their relative place. Only keep the order
        // as-is when the chapter numbers clearly run newest first already.
        val numbers = parsed.map { it.chapter_number }.filter { it >= 0 }
        var increases = 0
        var decreases = 0
        for (i in 1 until numbers.size) {
            if (numbers[i] > numbers[i - 1]) increases++
            if (numbers[i] < numbers[i - 1]) decreases++
        }
        return if (decreases > increases) parsed else parsed.reversed()
    }

    private fun parseChapterNumber(title: String): Float {
        val match = CHAPTER_NUMBER_REGEX.find(title) ?: return -1f
        return match.groupValues[1].toFloatOrNull() ?: -1f
    }

    companion object {
        private val CHAPTER_NUMBER_REGEX = Regex("""(\d+(?:\.\d+)?)""")

        fun encodeChapterUrl(comicId: String, epId: String): String {
            return Json.encodeToString(
                JsonArray.serializer(),
                JsonArray(
                    listOf(
                        kotlinx.serialization.json.JsonPrimitive(comicId),
                        kotlinx.serialization.json.JsonPrimitive(epId),
                    ),
                ),
            )
        }

        fun decodeChapterUrl(url: String): Pair<String, String> {
            return runCatching {
                val array = Json.parseToJsonElement(url).jsonArray
                array[0].jsonPrimitive.content to array[1].jsonPrimitive.content
            }.getOrDefault("" to url)
        }
    }
}

internal fun JsonObject.string(key: String): String? =
    this[key]?.jsonPrimitive?.contentOrNull

internal fun JsonObject.stringList(key: String): List<String> {
    val array = this[key] as? JsonArray ?: return emptyList()
    return array.mapNotNull { it.jsonPrimitive.contentOrNull }
}
