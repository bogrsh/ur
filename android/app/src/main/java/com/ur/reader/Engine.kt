package com.ur.reader

import android.content.Context
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.dankito.readability4j.Readability4J
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

@Serializable
data class Article(
    @SerialName("feed_title") val feedTitle: String = "",
    @SerialName("category") val category: String = "",
    @SerialName("title") val title: String = "",
    @SerialName("link") val link: String = "",
    @SerialName("timestamp") val timestamp: Long = 0L,
    @SerialName("has_time") val hasTime: Boolean = false,
    @SerialName("feed_order") val feedOrder: Int = 0
)

@Serializable
data class ReadEntry(
    @SerialName("read") val read: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long = 0L
)

@Serializable
data class FavEntry(
    @SerialName("article") val article: Article = Article(),
    @SerialName("deleted") val deleted: Boolean = false,
    @SerialName("updated_at") val updatedAt: Long = 0L
)

@Serializable
data class Config(
    @SerialName("webdav_url") val webdavUrl: String = "",
    @SerialName("webdav_user") val webdavUser: String = "",
    @SerialName("webdav_pass") val webdavPass: String = ""
)

data class FeedSource(val url: String, val customName: String, val category: String, val order: Int)
class UrStorage(context: Context) {
    private val dir = context.filesDir
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun writeAtomic(file: File, content: String) {
        val tmp = File(dir, "${file.name}.tmp")
        tmp.writeText(content)
        tmp.renameTo(file)
    }

    fun loadConfig(): Config {
        val f = File(dir, "config.json")
        return if (f.exists()) runCatching { json.decodeFromString<Config>(f.readText()) }.getOrDefault(Config()) else Config()
    }

    fun saveConfig(cfg: Config) = writeAtomic(File(dir, "config.json"), json.encodeToString(cfg))

    fun loadCache(): List<Article> {
        val f = File(dir, "cache.json")
        return if (f.exists()) runCatching { json.decodeFromString<List<Article>>(f.readText()) }.getOrDefault(emptyList()) else emptyList()
    }

    fun saveCache(list: List<Article>) = writeAtomic(File(dir, "cache.json"), json.encodeToString(list))

    fun parseReadMap(raw: String): Map<String, ReadEntry> {
        if (raw.isBlank()) return emptyMap()
        runCatching { json.decodeFromString<Map<String, ReadEntry>>(raw) }.getOrNull()?.let { return it }
        runCatching { json.decodeFromString<List<String>>(raw) }.getOrNull()?.let { legacy ->
            val now = System.currentTimeMillis() / 1000L
            return legacy.associateWith { ReadEntry(read = true, updatedAt = now) }
        }
        return emptyMap()
    }

    fun parseFavMap(raw: String): Map<String, FavEntry> {
        if (raw.isBlank()) return emptyMap()
        runCatching { json.decodeFromString<Map<String, FavEntry>>(raw) }.getOrNull()?.let { return it }
        runCatching { json.decodeFromString<List<Article>>(raw) }.getOrNull()?.let { legacy ->
            val now = System.currentTimeMillis() / 1000L
            return legacy.associate { it.link to FavEntry(article = it, deleted = false, updatedAt = now) }
        }
        return emptyMap()
    }

    fun loadReadEntries(): Map<String, ReadEntry> {
        val f = File(dir, "read.json")
        return if (f.exists()) parseReadMap(f.readText()) else emptyMap()
    }

    fun saveReadEntries(map: Map<String, ReadEntry>) = writeAtomic(File(dir, "read.json"), json.encodeToString(map))

    fun loadFavEntries(): Map<String, FavEntry> {
        val f = File(dir, "fav.json")
        return if (f.exists()) parseFavMap(f.readText()) else emptyMap()
    }

    fun saveFavEntries(map: Map<String, FavEntry>) = writeAtomic(File(dir, "fav.json"), json.encodeToString(map))

    suspend fun syncWebDav(cfg: Config): String = withContext(Dispatchers.IO) {
        val base = cfg.webdavUrl.trimEnd('/')
        if (base.isEmpty() || cfg.webdavUser.isEmpty()) return@withContext "Configure WebDAV in Cfg"
        val auth = Credentials.basic(cfg.webdavUser, cfg.webdavPass)
        val davDir = "$base/ur"

        fun davGet(name: String): String? {
            val req = Request.Builder().url("$davDir/$name").header("Authorization", auth).get().build()
            return runCatching { client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null } }.getOrNull()
        }

        fun davPut(name: String, content: String) {
            val body = content.toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder().url("$davDir/$name").header("Authorization", auth).put(body).build()
            runCatching { client.newCall(req).execute().close() }
        }

        val remoteSubs = davGet("subs.md") ?: return@withContext "Error: cannot reach /ur/subs.md"
        if (remoteSubs.isNotBlank()) writeAtomic(File(dir, "subs.md"), remoteSubs)

        val nowSec = System.currentTimeMillis() / 1000L

        val mergedRead = loadReadEntries().toMutableMap()
        davGet("read.json")?.let { raw ->
            parseReadMap(raw).forEach { (link, rEntry) ->
                val lEntry = mergedRead[link]
                if (lEntry == null || rEntry.updatedAt > lEntry.updatedAt) mergedRead[link] = rEntry
            }
        }
        val cutoff = nowSec - 60L * 24L * 3600L
        mergedRead.entries.removeIf { it.value.updatedAt in 1 until cutoff }
        saveReadEntries(mergedRead)
        davPut("read.json", json.encodeToString(mergedRead))

        val mergedFav = loadFavEntries().toMutableMap()
        davGet("fav.json")?.let { raw ->
            parseFavMap(raw).forEach { (link, rEntry) ->
                val lEntry = mergedFav[link]
                if (lEntry == null || rEntry.updatedAt > lEntry.updatedAt) mergedFav[link] = rEntry
            }
        }
        saveFavEntries(mergedFav)
        davPut("fav.json", json.encodeToString(mergedFav))

        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(java.util.Date())
        "OK ($timeStr)"
    }

    suspend fun refreshFeeds(): List<Article> = withContext(Dispatchers.IO) {
        val subsFile = File(dir, "subs.md")
        if (!subsFile.exists()) return@withContext emptyList()
        val sources = parseSubsMarkdown(subsFile.readText())
        val sem = Semaphore(10)
        val all = sources.map { src -> async { sem.withPermit { fetchSingleFeed(src) } } }.awaitAll().flatten()
        val sorted = all.sortedWith(compareByDescending<Article> { it.timestamp }.thenBy { it.feedOrder })
        if (sorted.isNotEmpty()) saveCache(sorted)
        sorted
    }

    private fun parseSubsMarkdown(md: String): List<FeedSource> {
        val result = mutableListOf<FeedSource>()
        var cat = ""
        var order = 0
        for (rawLine in md.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("##")) {
                cat = line.trimStart('#').trim()
                continue
            }
            if (line.startsWith("#")) continue
            val clean = line.trimStart('-', '*', ' ')
            val hashIdx = clean.indexOf('#')
            val url = if (hashIdx != -1) clean.substring(0, hashIdx).trim() else clean.trim()
            val name = if (hashIdx != -1) clean.substring(hashIdx + 1).trim() else ""
            if (url.startsWith("http://") || url.startsWith("https://")) {
                result.add(FeedSource(url, name, cat, order++))
            }
        }
        return result
    }

    private fun decodeBytes(bytes: ByteArray): String {
        val head = String(bytes.take(250).toByteArray(), Charsets.ISO_8859_1).lowercase()
        val charset = when {
            head.contains("koi8-r") -> Charset.forName("KOI8-R")
            head.contains("windows-1251") -> Charset.forName("Windows-1251")
            else -> Charsets.UTF_8
        }
        return String(bytes, charset)
    }

    private fun fetchSingleFeed(src: FeedSource): List<Article> {
        val req = Request.Builder().url(src.url).header("User-Agent", "Mozilla/5.0 UR-Android/1.0").build()
        val xml = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val bytes = resp.body?.source()?.apply { request(5L * 1024 * 1024) }?.buffer?.readByteArray() ?: return emptyList()
                decodeBytes(bytes)
            }
        }.getOrNull() ?: return emptyList()
        return parseRssXml(xml, src)
    }

    private fun parseRssXml(xml: String, src: FeedSource): List<Article> {
        val items = mutableListOf<Article>()
        runCatching {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(StringReader(xml))
            var feedTitle = ""
            var insideItem = false
            var title = ""
            var link = ""
            var pubDate = ""
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT && items.size < 15) {
                val tag = parser.name?.lowercase() ?: ""
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (tag == "item" || tag == "entry") {
                            insideItem = true; title = ""; link = ""; pubDate = ""
                        } else if (insideItem) {
                            when (tag) {
                                "title" -> title = parser.nextText().trim()
                                "link" -> {
                                    val href = parser.getAttributeValue(null, "href")
                                    val txt = parser.nextText().trim()
                                    val candidate = href ?: txt
                                    if (candidate.isNotEmpty() && (link.isEmpty() || parser.getAttributeValue(null, "rel") == "alternate")) {
                                        link = candidate
                                    }
                                }
                                "pubdate", "published", "updated" -> pubDate = parser.nextText().trim()
                            }
                        } else if (tag == "title" && feedTitle.isEmpty()) {
                            feedTitle = parser.nextText().trim()
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if ((tag == "item" || tag == "entry") && insideItem) {
                            insideItem = false
                            val finalFeed = src.customName.ifEmpty { feedTitle }
                            val ts = parseDate(pubDate)
                            items.add(Article(finalFeed, src.category, title, link, ts, ts > 0, src.order))
                        }
                    }
                }
                event = parser.next()
            }
        }
        return items
    }

    private fun parseDate(raw: String): Long {
        if (raw.isEmpty()) return 0L
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "EEE, dd MMM yyyy HH:mm:ss z",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd HH:mm:ss"
        )
        for (fmt in formats) {
            runCatching { return (SimpleDateFormat(fmt, Locale.ENGLISH).parse(raw)?.time ?: 0L) / 1000L }
        }
        return 0L
    }

    suspend fun fetchReaderText(url: String): String = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 UR-Android/1.0").build()
            val html = client.newCall(req).execute().use { resp ->
                val bytes = resp.body?.source()?.apply { request(5L * 1024 * 1024) }?.buffer?.readByteArray() ?: return@withContext ""
                decodeBytes(bytes)
            }
            val parsed = Readability4J(url, html).parse()
            val rawHtml = parsed.content ?: return@withContext parsed.textContent?.trim() ?: ""
            val withLinks = Regex("<a\\s+[^>]*href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .replace(rawHtml) { m ->
                    val href = m.groupValues[1].trim()
                    val label = m.groupValues[2].replace(Regex("<[^>]+>"), "").trim()
                    if (href.startsWith("http") && label.isNotEmpty() && label != href) "$label ($href)" else label
                }
            android.text.Html.fromHtml(withLinks, android.text.Html.FROM_HTML_MODE_COMPACT)
                .toString()
                .replace(Regex("\n{3,}"), "\n\n")
                .trim()
        }.getOrDefault("Failed to load article text.")
    }
}
