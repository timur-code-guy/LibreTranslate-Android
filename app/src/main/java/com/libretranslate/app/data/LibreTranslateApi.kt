package com.libretranslate.app.data

import android.content.Context as AndroidContext
import android.text.Html
import android.util.Base64
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MultipartBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.javascript.Context
import org.mozilla.javascript.ScriptableObject
import java.util.concurrent.TimeUnit
import java.io.File
import java.io.ByteArrayInputStream
import java.io.StringReader
import java.util.zip.ZipInputStream
import org.xmlpull.v1.XmlPullParser
import com.libretranslate.app.R
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Language(val code: String, val name: String, val targets: List<String>)

class LibreTranslateApi {
    companion object {
        const val MAX_TRANSLATION_CHARS = 10_000
        private const val MAX_COOKIES_PER_HOST = 64
        private val fakeEmojiResponses = setOf("😂", "🤪", "😜", "🤣", "😹", "🐒", "🙈", "🤡", "🥸", "😆", "🥴", "🐸", "🐤", "🐒🙊", "👀", "💩", "🤯", "😛", "🤥", "👻")
    }

    private val base = "https://libretranslate.com"
    private val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val cookieLock = Any()
    private val client = OkHttpClient.Builder().cookieJar(object : CookieJar {
        private val store = mutableMapOf<String, List<Cookie>>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            synchronized(cookieLock) {
                val now = System.currentTimeMillis()
                val replacements = cookies.map { Triple(it.name, it.domain, it.path) }.toSet()
                val existing = store[url.host].orEmpty().filter { cookie ->
                    cookie.expiresAt > now && Triple(cookie.name, cookie.domain, cookie.path) !in replacements
                }
                val updated = existing + cookies.filter { it.expiresAt > now }
                if (updated.isEmpty()) store.remove(url.host) else store[url.host] = updated.takeLast(MAX_COOKIES_PER_HOST)
            }
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> = synchronized(cookieLock) {
            store[url.host].orEmpty().filter { it.expiresAt > System.currentTimeMillis() && it.matches(url) }
        }
    }).connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()
    private val fileClient = client.newBuilder()
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(2, TimeUnit.MINUTES)
        .callTimeout(10, TimeUnit.MINUTES)
        .build()
    @Volatile private var secret: String? = null
    private val translationMutex = Mutex()

    suspend fun languages(): List<Language> = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$base/languages").header("User-Agent", userAgent).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Could not load languages" }
            val array = JSONArray(response.body?.string() ?: error("Empty language list response"))
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                Language(item.getString("code"), item.getString("name"), item.getJSONArray("targets").strings())
            }
        }
    }

    suspend fun translate(text: String, source: String, target: String): String {
        require(text.isNotBlank()) { "Text to translate cannot be empty" }
        require(text.length <= MAX_TRANSLATION_CHARS) { "Text exceeds the $MAX_TRANSLATION_CHARS character limit" }
        return translationMutex.withLock { withContext(Dispatchers.IO) {
        repeat(2) { attempt ->
            val currentSecret = secret ?: createSecret().also { secret = it }
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("q", text).addFormDataPart("source", source).addFormDataPart("target", target)
                .addFormDataPart("format", "text").addFormDataPart("alternatives", "3")
                .addFormDataPart("api_key", "").addFormDataPart("secret", currentSecret).build()
            val request = Request.Builder().url("$base/translate").header("User-Agent", userAgent)
                .header("Origin", base).header("Referer", "$base/").post(body).build()
            val response = client.newCall(request).execute()
            val code = response.code
            val data = response.use { JSONObject(it.body?.string().orEmpty()) }
            val translation = data.optString("translatedText")
            if (code == 400 || isEmojiFake(translation)) {
                if (attempt == 0) { secret = null; return@repeat }
                error(data.optString("error").ifBlank { "Translation could not be verified. Please try again." })
            }
            if (data.has("error")) error(data.getString("error"))
            if (code !in 200..299) error("Translation failed ($code)")
            return@withContext translation
        }
        error("Translation could not be verified. Please try again.")
        } }
    }

    suspend fun translateFile(file: File, fileName: String, source: String, target: String): ByteArray =
        translationMutex.withLock { withContext(Dispatchers.IO) {
            repeat(2) { attempt ->
                val currentSecret = secret ?: createSecret().also { secret = it }
                val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("file", fileName, file.asRequestBody("application/octet-stream".toMediaTypeOrNull()))
                    .addFormDataPart("source", source)
                    .addFormDataPart("target", target)
                    .addFormDataPart("api_key", "")
                    .addFormDataPart("secret", currentSecret)
                    .build()
                val request = Request.Builder().url("$base/translate_file")
                    .header("User-Agent", userAgent)
                    .header("Origin", base)
                    .header("Referer", "$base/")
                    .post(body)
                    .build()
                val response = fileClient.newCall(request).execute()
                val status = response.code
                val responseText = response.use { it.body?.string().orEmpty() }
                val result = runCatching { JSONObject(responseText) }.getOrNull()
                if (status == 400 || result?.has("error") == true && attempt == 0) {
                    secret = null
                    if (attempt == 0) return@repeat
                }
                if (status !in 200..299 || result?.has("error") == true) {
                    error(result?.optString("error").orEmpty().ifBlank { "File translation failed ($status)" })
                }
                val downloadUrl = result?.optString("translatedFileUrl").orEmpty()
                check(downloadUrl.startsWith("$base/")) { "Invalid translated file URL" }
                val download = Request.Builder().url(downloadUrl).header("User-Agent", userAgent).build()
                fileClient.newCall(download).execute().use { downloaded ->
                    check(downloaded.isSuccessful) { "Could not download translated file (${downloaded.code})" }
                    return@withContext downloaded.body?.bytes() ?: error("Translated file is empty")
                }
            }
            error("File translation could not be verified. Please try again.")
        } }

    suspend fun previewText(context: AndroidContext, bytes: ByteArray, fileName: String): String = withContext(Dispatchers.IO) {
        when (fileName.substringAfterLast('.', "").lowercase()) {
            "txt", "srt" -> String(bytes, Charsets.UTF_8)
            "html" -> Html.fromHtml(String(bytes, Charsets.UTF_8), Html.FROM_HTML_MODE_LEGACY).toString()
            "pdf" -> {
                PDFBoxResourceLoader.init(context.applicationContext)
                PDDocument.load(bytes).use { PDFTextStripper().getText(it) }
            }
            else -> {
                val extension = fileName.substringAfterLast('.', "").lowercase()
                val entries = mutableListOf<Pair<String, String>>()
                ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                    var entry = zip.nextEntry
                    while (entry != null) {
                        val path = entry.name
                        val supported = when (extension) {
                            "docx" -> path == "word/document.xml"
                            "pptx" -> path.matches(Regex("ppt/slides/slide\\d+\\.xml"))
                            "odt", "odp" -> path == "content.xml"
                            "epub" -> path.endsWith(".xhtml", true) || path.endsWith(".html", true) || path.endsWith(".htm", true)
                            else -> false
                        }
                        if (supported) entries += path to zip.readBytes().toString(Charsets.UTF_8)
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
                val orderedEntries = when (extension) {
                    "pptx" -> entries.sortedBy { it.first.substringAfterLast("slide").substringBefore('.').toIntOrNull() ?: Int.MAX_VALUE }
                    else -> entries
                }
                orderedEntries.joinToString("\n\n") { (_, xml) -> extractXmlText(xml) }.trim()
            }
        }.ifBlank { context.getString(R.string.preview_empty) }
    }

    private fun extractXmlText(xml: String): String {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        val text = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.TEXT) text.append(parser.text)
            if (event == XmlPullParser.END_TAG && parser.name in setOf("p", "h1", "h2", "h3", "div", "br")) text.append('\n')
            event = parser.next()
        }
        return text.toString().replace(Regex("[ \\t]+\\n"), "\n").trim()
    }

    private fun createSecret(): String {
        val home = Request.Builder().url("$base/").header("User-Agent", userAgent).build()
        client.newCall(home).execute().use { check(it.isSuccessful) { "Could not start translation session" }; it.body?.string() }
        val request = Request.Builder().url("$base/js/app.js?v=1.10.0").header("User-Agent", userAgent).build()
        val script = client.newCall(request).execute().use { check(it.isSuccessful) { "Could not load translation session" }; it.body!!.string() }
        val start = script.indexOf("self[_=String.fromCharCode")
        check(start >= 0) { "Secret block not found" }
        var depth = 0
        var end = -1
        for (index in start until script.length) {
            when (script[index]) { '(' -> depth++; ')' -> depth--; ';' -> if (depth <= 0) { end = index; break } }
        }
        check(end >= 0) { "Secret block is incomplete" }
        val expression = script.substring(start, end + 1)
        val context = Context.enter()
        val encoded = try {
            context.optimizationLevel = -1
            val scope = context.initSafeStandardObjects()
            context.evaluateString(scope, "var self={};var navigator={webdriver:false};$expression;self", "secret", 1, null)
            val self = ScriptableObject.getProperty(scope, "self") as org.mozilla.javascript.Scriptable
            Context.toString(ScriptableObject.getProperty(self, "apiSecret"))
        } finally { Context.exit() }
        return String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8).also { check(it.length == 7) { "Translation session secret is invalid" } }
    }

    private fun isEmojiFake(value: String): Boolean {
        val normalized = value.trim()
        if (normalized.isEmpty()) return false
        if (normalized in fakeEmojiResponses) return true
        return normalized.codePoints().toArray().all { codePoint ->
            Character.isWhitespace(codePoint) || String(Character.toChars(codePoint)) in fakeEmojiResponses
        }
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
}
