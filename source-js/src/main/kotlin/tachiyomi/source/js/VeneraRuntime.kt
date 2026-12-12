package tachiyomi.source.js

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.JsObject
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.binding.toJsObject
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.random.Random

/**
 * Runs one Venera-style JavaScript comic source in its own QuickJS instance.
 *
 * The source script sees the Venera API from `assets/venera_api.js`; calls
 * into the host arrive here as messages. Synchronous API surface (Convert,
 * HtmlDocument, storage) is handled by [handleSyncMessage], network and
 * timers by [handleAsyncMessage]. Results are returned to Mihon through the
 * JSON bridge in `assets/venera_bridge.js`.
 */
class VeneraRuntime(
    private val context: Context,
    private val network: NetworkHelper,
    private val sourceKey: String,
    private val script: String,
) {

    private val engine: QuickJs = QuickJs.create(Dispatchers.Default)
    private val mutex = Mutex()
    private var initialized = false

    private val preferences =
        context.getSharedPreferences("venera_js_$sourceKey", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    /** Setting defaults from the source definition, filled after init. */
    private var settingDefaults: Map<String, JsonElement> = emptyMap()

    private val htmlHost = HtmlHost()

    init {
        engine.memoryLimit = 128L * 1024 * 1024
        engine.maxStackSize = 1024L * 1024
        // Sources legitimately wait on slow networks and rate-limit delays
        // (e.g. copy_manga retries after up to 40s), so no evaluation timeout.
        engine.evaluationTimeoutMillis = 600_000
        engine.function<Any?>("__hostSync") { args ->
            handleSyncMessage(args[0] as JsObject)
        }
        engine.asyncFunction<Any?>("__hostAsync") { args ->
            handleAsyncMessage(args[0] as JsObject)
        }
    }

    suspend fun meta(): JsonObject = callBridge("meta")

    suspend fun explore(page: Int): JsonObject = callBridge("explore", page.toString())

    suspend fun search(keyword: String, page: Int): JsonObject =
        callBridge("search", jsonString(keyword), page.toString())

    suspend fun loadInfo(comicId: String): JsonObject =
        callBridge("loadInfo", jsonString(comicId))

    suspend fun loadEp(comicId: String, epId: String): JsonObject =
        callBridge("loadEp", jsonString(comicId), jsonString(epId))

    suspend fun login(account: String, password: String): JsonObject =
        callBridge("login", jsonString(account), jsonString(password))

    suspend fun logout(): JsonObject = callBridge("logout")

    fun close() {
        runCatching { engine.close() }
    }

    private fun jsonString(value: String): String =
        Json.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(value))

    private suspend fun callBridge(function: String, vararg args: String): JsonObject {
        ensureInitialized()
        val expression = "__mihon.$function(${args.joinToString(", ")})"
        // Top-level await: evaluate() does not unwrap a returned Promise, it
        // would convert the Promise object itself to a string.
        val result = mutex.withLock {
            engine.evaluate<String?>(
                "await $expression",
                filename = "bridge.js",
            )
        }
        checkNotNull(result) { "JS source $sourceKey returned no result for $function" }
        return json.parseToJsonElement(result).jsonObject
    }

    private suspend fun ensureInitialized() {
        if (initialized) return
        mutex.withLock {
            if (initialized) return
            val api = readAsset("venera_api.js")
            engine.evaluate<Any?>(api, filename = "venera_api.js")
            val className = CLASS_REGEX.find(script)?.groupValues?.get(1)
                ?: error("No ComicSource class found in $sourceKey.js")
            // Instantiate in the same evaluation: the source class is a lexical
            // declaration and may not be visible to a later evaluate() call.
            engine.evaluate<Any?>(
                script + "\n;globalThis.__source = new $className();",
                filename = "$sourceKey.js",
            )
            val bridge = readAsset("venera_bridge.js")
            engine.evaluate<Any?>(bridge, filename = "venera_bridge.js")
            val meta = engine.evaluate<String>("__mihon.meta()", filename = "meta.js")
            val metaJson = json.parseToJsonElement(meta).jsonObject
            settingDefaults = (metaJson["settings"] as? JsonObject)
                ?.mapValues { (_, value) ->
                    (value as? JsonObject)?.get("default") ?: JsonNull
                }
                ?: emptyMap()
            // init() may refresh endpoints or tokens; give it a bounded chance
            // without letting a long-lived timer block the first call forever.
            withTimeoutOrNull(INIT_TIMEOUT_MS) {
                runCatching {
                    engine.evaluate<Any?>(
                        "if (__source.init) await __source.init();",
                        filename = "init.js",
                    )
                }.onFailure { Log.w(TAG, "init() failed for $sourceKey", it) }
            }
            initialized = true
        }
    }

    private fun readAsset(name: String): String =
        context.assets.open(name).bufferedReader().use { it.readText() }

    // region Host messages

    private fun handleSyncMessage(message: JsObject): Any? {
        return when (message["method"] as? String) {
            "convert" -> ConvertHost.convert(message)
            "html" -> htmlHost.handle(message)
            "load_data" -> loadData(message["data_key"] as String)
            "save_data" -> {
                saveData(message["data_key"] as String, message["data"])
                null
            }
            "delete_data" -> {
                preferences.edit().remove(dataKey(message["data_key"] as String)).apply()
                null
            }
            "load_setting" -> loadSetting(message["setting_key"] as String)
            "isLogged" -> loadData("account") != null
            "uuid" -> UUID.randomUUID().toString()
            "log" -> {
                Log.i(TAG, "[$sourceKey] ${message["title"]}: ${message["content"]}")
                null
            }
            "getLocale" -> {
                val locale = Locale.getDefault()
                "${locale.language}_${locale.country}"
            }
            "getPlatform" -> "android"
            "cookie" -> when (message["function"] as? String) {
                "set" -> {
                    setCookies(message)
                    null
                }
                "delete" -> {
                    deleteCookies(message["url"] as String)
                    null
                }
                else -> null
            }
            "UI" -> handleUiSync(message)
            else -> null
        }
    }

    private suspend fun handleAsyncMessage(message: JsObject): Any? {
        return when (message["method"] as? String) {
            "http" -> httpRequest(message)
            "delay" -> {
                val time = (message["time"] as? Number)?.toLong() ?: 0L
                if (time > 0) delay(time)
                null
            }
            "cookie" -> getCookies(message["url"] as String)
            "UI" -> null // Dialogs are not wired up yet; sources get a null result.
            "getClipboard" -> ""
            "setClipboard" -> null
            else -> null
        }
    }

    private fun handleUiSync(message: JsObject): Any? {
        return when (message["function"] as? String) {
            "showMessage" -> {
                Log.i(TAG, "[$sourceKey] ${message["message"]}")
                null
            }
            "showLoading" -> Random.nextInt(1, Int.MAX_VALUE)
            else -> null
        }
    }

    // endregion

    // region Storage

    private fun dataKey(key: String) = "data:$key"
    private fun settingKey(key: String) = "setting:$key"

    private fun loadData(key: String): Any? {
        val stored = preferences.getString(dataKey(key), null) ?: return null
        return jsonElementToAny(json.parseToJsonElement(stored))
    }

    private fun saveData(key: String, value: Any?) {
        val element = anyToJsonElement(value)
        preferences.edit().putString(dataKey(key), element.toString()).apply()
    }

    private fun loadSetting(key: String): Any? {
        val stored = preferences.getString(settingKey(key), null)
        if (stored != null) {
            return jsonElementToAny(json.parseToJsonElement(stored))
        }
        return settingDefaults[key]?.let { jsonElementToAny(it) }
    }

    fun saveSetting(key: String, value: JsonElement) {
        preferences.edit().putString(settingKey(key), value.toString()).apply()
    }

    fun storedSetting(key: String): JsonElement? {
        val stored = preferences.getString(settingKey(key), null) ?: return null
        return json.parseToJsonElement(stored)
    }

    // endregion

    // region Network

    private suspend fun httpRequest(message: JsObject): Any? {
        val method = (message["http_method"] as? String) ?: "GET"
        val url = message["url"] as? String
            ?: return mapOf("error" to "Missing url").toJsObject()
        val bytes = message["bytes"] as? Boolean ?: false
        val headers = (message["headers"] as? Map<*, *>) ?: emptyMap<Any, Any>()
        val data = message["data"]

        val request = try {
            buildRequest(method, url, headers, data)
        } catch (e: Exception) {
            return mapOf("error" to (e.message ?: e.toString())).toJsObject()
        }

        return withContext(Dispatchers.IO) {
            try {
                network.client.newCall(request).execute().use { response ->
                    val responseHeaders = mutableMapOf<String, Any?>()
                    for ((name, value) in response.headers) {
                        responseHeaders[name] = value
                        responseHeaders[name.lowercase()] = value
                    }
                    val body: Any? = if (bytes) {
                        response.body.bytes().toUByteArray()
                    } else {
                        response.body.string()
                    }
                    mapOf(
                        "status" to response.code,
                        "headers" to responseHeaders.toJsObject(),
                        "body" to body,
                    ).toJsObject()
                }
            } catch (e: Exception) {
                mapOf("error" to (e.message ?: e.toString())).toJsObject()
            }
        }
    }

    private fun buildRequest(
        method: String,
        url: String,
        headers: Map<*, *>,
        data: Any?,
    ): Request {
        val builder = Request.Builder().url(url)
        val headerBuilder = Headers.Builder()
        var contentType: String? = null
        for ((name, value) in headers) {
            val headerName = name.toString()
            val headerValue = value?.toString() ?: continue
            if (headerName.equals("Content-Type", ignoreCase = true)) {
                contentType = headerValue
            }
            runCatching { headerBuilder.add(headerName, headerValue) }
        }
        builder.headers(headerBuilder.build())

        val body = when (data) {
            null -> null
            is String -> data.toRequestBody(
                (contentType ?: "text/plain; charset=utf-8").toMediaTypeOrNull(),
            )
            is UByteArray -> data.toByteArray().toRequestBody(
                (contentType ?: "application/octet-stream").toMediaTypeOrNull(),
            )
            is ByteArray -> data.toRequestBody(
                (contentType ?: "application/octet-stream").toMediaTypeOrNull(),
            )
            is Map<*, *> -> FormBody.Builder().apply {
                for ((name, value) in data) {
                    add(name.toString(), value?.toString() ?: "")
                }
            }.build()
            else -> data.toString().toRequestBody(
                (contentType ?: "text/plain; charset=utf-8").toMediaTypeOrNull(),
            )
        }

        when (method.uppercase()) {
            "GET" -> builder.get()
            "HEAD" -> builder.head()
            "DELETE" -> if (body != null) builder.delete(body) else builder.delete()
            else -> builder.method(method.uppercase(), body ?: "".toRequestBody(null))
        }
        return builder.build()
    }

    private fun setCookies(message: JsObject) {
        val url = normalizeUrl(message["url"] as String)
        val cookies = message["cookies"] as? List<*> ?: return
        val manager = CookieManager.getInstance()
        for (cookie in cookies) {
            val map = cookie as? Map<*, *> ?: continue
            val name = map["name"]?.toString() ?: continue
            val value = map["value"]?.toString() ?: ""
            val domain = map["domain"]?.toString()
            val cookieString = buildString {
                append("$name=$value; Path=/")
                if (!domain.isNullOrBlank()) append("; Domain=$domain")
            }
            manager.setCookie(url, cookieString)
        }
        manager.flush()
    }

    private fun getCookies(url: String): Any? {
        val httpUrl = normalizeUrl(url).toHttpUrlOrNull() ?: return emptyList<Any?>()
        return network.cookieJar.get(httpUrl).map { cookie: Cookie ->
            mapOf(
                "name" to cookie.name,
                "value" to cookie.value,
                "domain" to cookie.domain,
            ).toJsObject()
        }
    }

    private fun deleteCookies(url: String) {
        val httpUrl = normalizeUrl(url).toHttpUrlOrNull() ?: return
        network.cookieJar.remove(httpUrl)
    }

    private fun normalizeUrl(url: String): String {
        return if (url.startsWith("http://") || url.startsWith("https://")) {
            url
        } else {
            "https://$url"
        }
    }

    // endregion

    companion object {
        private const val TAG = "VeneraJsSource"
        private const val INIT_TIMEOUT_MS = 15_000L
        private val CLASS_REGEX = Regex("""class\s+(\w+)\s+extends\s+ComicSource""")
    }
}

/** Converts between JS values crossing the bridge and JSON for storage. */
internal fun anyToJsonElement(value: Any?): JsonElement {
    return when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value.toDouble())
        is String -> JsonPrimitive(value)
        is UByteArray -> buildJsonArray { value.forEach { add(JsonPrimitive(it.toInt())) } }
        is ByteArray -> buildJsonArray { value.forEach { add(JsonPrimitive(it.toInt())) } }
        is List<*> -> buildJsonArray { value.forEach { add(anyToJsonElement(it)) } }
        is Map<*, *> -> buildJsonObject {
            for ((key, entryValue) in value) {
                put(key.toString(), anyToJsonElement(entryValue))
            }
        }
        else -> JsonPrimitive(value.toString())
    }
}

internal fun jsonElementToAny(element: JsonElement): Any? {
    return when (element) {
        is JsonNull -> null
        is JsonPrimitive -> when {
            element.isString -> element.contentOrNull
            element.booleanOrNull != null -> element.booleanOrNull
            else -> element.doubleOrNull
        }
        is JsonArray -> element.map { jsonElementToAny(it) }
        is JsonObject -> element.mapValues { jsonElementToAny(it.value) }.toJsObject()
    }
}

internal fun anyToBytes(value: Any?): ByteArray {
    return when (value) {
        null -> ByteArray(0)
        is UByteArray -> value.toByteArray()
        is ByteArray -> value
        is String -> value.toByteArray(Charsets.UTF_8)
        is List<*> -> ByteArray(value.size) { (value[it] as Number).toByte() }
        else -> value.toString().toByteArray(Charsets.UTF_8)
    }
}

/** The `Convert` API: encodings, hashes, HMAC and AES decryption. */
internal object ConvertHost {

    fun convert(message: JsObject): Any? {
        val type = message["type"] as? String ?: return null
        val isEncode = message["isEncode"] as? Boolean ?: true
        val value = message["value"]
        return when (type) {
            "utf8" -> if (isEncode) {
                (value as String).toByteArray(Charsets.UTF_8).toUByteArray()
            } else {
                anyToBytes(value).toString(Charsets.UTF_8)
            }
            "gbk" -> {
                val charset = Charset.forName("GBK")
                if (isEncode) {
                    (value as String).toByteArray(charset).toUByteArray()
                } else {
                    anyToBytes(value).toString(charset)
                }
            }
            "base64" -> if (isEncode) {
                android.util.Base64.encodeToString(anyToBytes(value), android.util.Base64.NO_WRAP)
            } else {
                android.util.Base64.decode(value as String, android.util.Base64.DEFAULT)
                    .toUByteArray()
            }
            "md5", "sha1", "sha256", "sha512" -> {
                val algorithm = when (type) {
                    "md5" -> "MD5"
                    "sha1" -> "SHA-1"
                    "sha256" -> "SHA-256"
                    else -> "SHA-512"
                }
                MessageDigest.getInstance(algorithm)
                    .digest(anyToBytes(value))
                    .toUByteArray()
            }
            "hmac" -> {
                val hash = (message["hash"] as? String) ?: "sha256"
                val algorithm = when (hash.lowercase()) {
                    "md5" -> "HmacMD5"
                    "sha1" -> "HmacSHA1"
                    "sha512" -> "HmacSHA512"
                    else -> "HmacSHA256"
                }
                val mac = Mac.getInstance(algorithm)
                mac.init(SecretKeySpec(anyToBytes(message["key"]), algorithm))
                val result = mac.doFinal(anyToBytes(value))
                if (message["isString"] as? Boolean == true) {
                    result.joinToString("") { "%02x".format(it) }
                } else {
                    result.toUByteArray()
                }
            }
            "aes-ecb" -> decryptAes(
                "AES/ECB/PKCS5Padding",
                anyToBytes(value),
                anyToBytes(message["key"]),
                null,
            )
            "aes-cbc" -> decryptAes(
                "AES/CBC/PKCS5Padding",
                anyToBytes(value),
                anyToBytes(message["key"]),
                anyToBytes(message["iv"]),
            )
            "aes-cfb" -> decryptAes(
                aesSegmentTransformation("CFB", message["blockSize"]),
                anyToBytes(value),
                anyToBytes(message["key"]),
                anyToBytes(message["key"]).copyOf(16),
            )
            "aes-ofb" -> decryptAes(
                aesSegmentTransformation("OFB", message["blockSize"]),
                anyToBytes(value),
                anyToBytes(message["key"]),
                anyToBytes(message["key"]).copyOf(16),
            )
            else -> throw IllegalArgumentException("Unsupported convert type: $type")
        }
    }

    private fun aesSegmentTransformation(mode: String, blockSize: Any?): String {
        val size = (blockSize as? Number)?.toInt()
        return if (size != null && size in listOf(8, 16, 32, 64, 128)) {
            "AES/$mode$size/NoPadding"
        } else {
            "AES/$mode/NoPadding"
        }
    }

    private fun decryptAes(
        transformation: String,
        value: ByteArray,
        key: ByteArray,
        iv: ByteArray?,
    ): UByteArray {
        val cipher = Cipher.getInstance(transformation)
        val keySpec = SecretKeySpec(key, "AES")
        if (iv != null) {
            cipher.init(Cipher.DECRYPT_MODE, keySpec, IvParameterSpec(iv.copyOf(16)))
        } else {
            cipher.init(Cipher.DECRYPT_MODE, keySpec)
        }
        return cipher.doFinal(value).toUByteArray()
    }
}

/** The `HtmlDocument` API, backed by Jsoup. */
internal class HtmlHost {

    private class ParsedDocument(val document: Document) {
        val elements = mutableMapOf<Int, Element>()
        val nodes = mutableMapOf<Int, Node>()
        var nextKey = 1

        fun keyFor(element: Element): Int {
            val key = nextKey++
            elements[key] = element
            return key
        }

        fun keyForNode(node: Node): Int {
            val key = nextKey++
            nodes[key] = node
            return key
        }
    }

    private val documents = mutableMapOf<Int, ParsedDocument>()

    fun handle(message: JsObject): Any? {
        val function = message["function"] as? String ?: return null
        val docKey = (message["doc"] as? Number)?.toInt()
            ?: (message["key"] as? Number)?.toInt()
            ?: return null

        if (function == "parse") {
            val html = message["data"] as? String ?: ""
            documents[docKey] = ParsedDocument(Jsoup.parse(html))
            return null
        }
        if (function == "dispose") {
            documents.remove(docKey)
            return null
        }

        val parsed = documents[docKey] ?: return null
        val elementKey = (message["key"] as? Number)?.toInt()
        val element = elementKey?.let { parsed.elements[it] }
        val query = message["query"] as? String

        return when (function) {
            "querySelector" -> parsed.document.selectFirst(query!!)?.let { parsed.keyFor(it) }
            "querySelectorAll" -> parsed.document.select(query!!).map { parsed.keyFor(it) }
            "getElementById" -> parsed.document.getElementById(message["id"] as String)
                ?.let { parsed.keyFor(it) }
            "dom_querySelector" -> element?.selectFirst(query!!)?.let { parsed.keyFor(it) }
            "dom_querySelectorAll" -> element?.select(query!!)?.map { parsed.keyFor(it) }
                ?: emptyList<Int>()
            "getText" -> element?.let { elementText(it) }
            "getAttributes" -> element?.attributes()
                ?.associate { it.key to it.value }
                ?.toJsObject()
            "getChildren" -> element?.children()?.map { parsed.keyFor(it) } ?: emptyList<Int>()
            "getNodes" -> element?.childNodes()?.map { parsed.keyForNode(it) } ?: emptyList<Int>()
            "getInnerHTML" -> element?.html()
            "getParent" -> element?.parent()?.let { parsed.keyFor(it) }
            "getClassNames" -> element?.classNames()?.toList() ?: emptyList<String>()
            "getId" -> element?.id()?.ifEmpty { null }
            "getLocalName" -> element?.tagName()
            "getPreviousSibling" -> element?.previousElementSibling()?.let { parsed.keyFor(it) }
            "getNextSibling" -> element?.nextElementSibling()?.let { parsed.keyFor(it) }
            "node_text" -> elementKey?.let { parsed.nodes[it] }?.let { node ->
                when (node) {
                    is Element -> elementText(node)
                    else -> node.outerHtml()
                }
            }
            "node_type" -> elementKey?.let { parsed.nodes[it] }?.let { node ->
                when (node.nodeName()) {
                    "#text" -> "text"
                    "#comment" -> "comment"
                    "#document" -> "document"
                    else -> if (node is Element) "element" else "unknown"
                }
            }
            "node_toElement" -> (elementKey?.let { parsed.nodes[it] } as? Element)
                ?.let { parsed.keyFor(it) }
            else -> null
        }
    }

    private fun elementText(element: Element): String {
        return when (element.tagName()) {
            "script", "style" -> element.data()
            else -> element.text()
        }
    }
}
