package com.ur.reader

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import net.dankito.readability4j.Readability4J
import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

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

@Serializable
data class FeedMeta(
    @SerialName("etag") val etag: String = "",
    @SerialName("last_modified") val lastModified: String = ""
)

data class FeedSource(val url: String, val customName: String, val category: String, val order: Int)

private val SCRIPT_STYLE_REGEX = Regex("(?is)<(script|style|head|nav|footer)[^>]*>.*?</\\1>")
private val LINK_TAG_REGEX = Regex("<a\\s+[^>]*href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
private val HTML_TAG_REGEX = Regex("<[^>]+>")
private val MULTI_NEWLINE_REGEX = Regex("\n{3,}")
private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

class UrStorage(context: Context) {
    var lastDebugMsg: String = ""
    private val dir = context.filesDir
    private val articlesCacheDir = File(context.cacheDir, "articles_cache").apply { mkdirs() }
    private val syncMutex = Mutex()
    private val fileLock = Any()

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false; encodeDefaults = true }
    private val prettyJson = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    private val feedClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .protocols(listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(20, 30, TimeUnit.SECONDS))
        .build()

    private val davClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(4, 60, TimeUnit.SECONDS))
        .build()

    private fun writeAtomic(file: File, content: String) {
        synchronized(fileLock) {
            val tmp = File(dir, "${file.name}.${Thread.currentThread().id}.tmp")
            tmp.writeText(content)
            tmp.renameTo(file)
        }
    }

    fun loadConfig(): Config {
        val f = File(dir, "config.json")
        return if (f.exists()) runCatching { json.decodeFromString<Config>(f.readText()) }.getOrDefault(Config()) else Config()
    }

    fun saveConfig(cfg: Config) = writeAtomic(File(dir, "config.json"), prettyJson.encodeToString(cfg))

    fun loadSources(): List<FeedSource> {
        val f = File(dir, "subs.md")
        return if (f.exists()) parseSubsMarkdown(f.readText()) else emptyList()
    }

    fun loadCache(): List<Article> {
        val f = File(dir, "cache.json")
        return if (f.exists()) runCatching { json.decodeFromString<List<Article>>(f.readText()) }.getOrDefault(emptyList()) else emptyList()
    }

    fun saveCache(list: List<Article>) = writeAtomic(File(dir, "cache.json"), json.encodeToString(list))

    private fun loadFeedMeta(): MutableMap<String, FeedMeta> {
        val f = File(dir, "feed_meta.json")
        return if (f.exists()) {
            runCatching { json.decodeFromString<Map<String, FeedMeta>>(f.readText()).toMutableMap() }.getOrDefault(mutableMapOf())
        } else {
            mutableMapOf()
        }
    }

    private fun saveFeedMeta(map: Map<String, FeedMeta>) = writeAtomic(File(dir, "feed_meta.json"), json.encodeToString(map))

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

    fun saveReadEntries(map: Map<String, ReadEntry>) = writeAtomic(File(dir, "read.json"), prettyJson.encodeToString(map))

    fun loadFavEntries(): Map<String, FavEntry> {
        val f = File(dir, "fav.json")
        return if (f.exists()) parseFavMap(f.readText()) else emptyMap()
    }

    fun saveFavEntries(map: Map<String, FavEntry>) = writeAtomic(File(dir, "fav.json"), prettyJson.encodeToString(map))

    suspend fun syncWebDav(cfg: Config): String = withContext(Dispatchers.IO) {
        val base = cfg.webdavUrl.trimEnd('/')
        if (base.isEmpty() || cfg.webdavUser.isEmpty()) return@withContext "Configure WebDAV in Cfg"

        syncMutex.withLock {
            val auth = Credentials.basic(cfg.webdavUser, cfg.webdavPass)
            val davDir = "$base/ur"

            fun davGet(name: String): Pair<Int, String?> {
                repeat(2) { attempt ->
                    val req = Request.Builder().url("$davDir/$name").header("Authorization", auth).get().build()
                    try {
                        davClient.newCall(req).execute().use { resp ->
                            return resp.code to (if (resp.isSuccessful) resp.body?.string() else null)
                        }
                    } catch (e: SocketTimeoutException) {
                        if (attempt == 1) return -1 to null
                        Thread.sleep(400)
                    } catch (_: Exception) {
                        return -2 to null
                    }
                }
                return -1 to null
            }

            fun davPut(name: String, content: String, contentType: String = "application/json; charset=utf-8"): Boolean {
                repeat(2) { attempt ->
                    val body = content.toRequestBody(contentType.toMediaType())
                    val req = Request.Builder().url("$davDir/$name").header("Authorization", auth).put(body).build()
                    try {
                        davClient.newCall(req).execute().use { resp ->
                            return resp.isSuccessful
                        }
                    } catch (e: SocketTimeoutException) {
                        if (attempt == 1) return false
                        Thread.sleep(400)
                    } catch (_: Exception) {
                        return false
                    }
                }
                return false
            }

            val subsDeferred = async { davGet("subs.md") }
            val readDeferred = async { davGet("read.json") }
            val favDeferred = async { davGet("fav.json") }

            val (subsCode, remoteSubs) = subsDeferred.await()
            val (readCode, remoteReadRaw) = readDeferred.await()
            val (favCode, remoteFavRaw) = favDeferred.await()

            if (subsCode == -1 || readCode == -1 || favCode == -1) {
                return@withContext "Sync timeout (will retry)"
            }
            if (subsCode == -2 || readCode == -2 || favCode == -2) {
                return@withContext "Sync network error"
            }

            if (subsCode == 200 && !remoteSubs.isNullOrBlank()) {
                val localSubsFile = File(dir, "subs.md")
                val localSubs = if (localSubsFile.exists()) localSubsFile.readText() else ""
                if (localSubs.trim() != remoteSubs.trim()) {
                    writeAtomic(localSubsFile, remoteSubs)
                }
            } else if (subsCode == 404) {

val localSubsFile = File(dir, "subs.md")
if (localSubsFile.exists()) {
davPut("subs.md", localSubsFile.readText(), "text/markdown; charset=utf-8")
}
}
val nowSec = System.currentTimeMillis() / 1000L
// LWW-слияние read.json
val mergedRead = loadReadEntries().toMutableMap()
val remoteRead = if (readCode == 200 && remoteReadRaw != null) parseReadMap(remoteReadRaw) else emptyMap()
var readChanged = false
remoteRead.forEach { (link, rEntry) ->
val lEntry = mergedRead[link]
if (lEntry == null || rEntry.updatedAt > lEntry.updatedAt) {
mergedRead[link] = rEntry
readChanged = true
}
}
val cutoff = nowSec - 60L * 24L * 3600L
if (mergedRead.entries.removeIf { it.value.updatedAt in 1 until cutoff }) {
readChanged = true
}
saveReadEntries(mergedRead)
val needReadUpload = readCode != 200 ||
mergedRead.size != remoteRead.size ||
mergedRead.any { (k, v) -> (remoteRead[k]?.updatedAt ?: 0L) < v.updatedAt }
if (needReadUpload) {
davPut("read.json", prettyJson.encodeToString(mergedRead))
}
// LWW-слияние fav.json
val mergedFav = loadFavEntries().toMutableMap()
val remoteFav = if (favCode == 200 && remoteFavRaw != null) parseFavMap(remoteFavRaw) else emptyMap()
remoteFav.forEach { (link, rEntry) ->
val lEntry = mergedFav[link]
if (lEntry == null || rEntry.updatedAt > lEntry.updatedAt) {
mergedFav[link] = rEntry
}
}
saveFavEntries(mergedFav)
val needFavUpload = favCode != 200 ||
mergedFav.size != remoteFav.size ||
mergedFav.any { (k, v) -> (remoteFav[k]?.updatedAt ?: 0L) < v.updatedAt }
if (needFavUpload) {
davPut("fav.json", prettyJson.encodeToString(mergedFav))
}
val timeStr = TIME_FMT.format(Instant.now().atZone(ZoneId.systemDefault()))
"OK ($timeStr)"
}
}
suspend fun refreshFeeds(): List<Article> = withContext(Dispatchers.IO) {
val subsFile = File(dir, "subs.md")
if (!subsFile.exists()) {
lastDebugMsg = "No subs.md"
return@withContext emptyList()
}
val sources = parseSubsMarkdown(subsFile.readText())
        if (lastDebugMsg.isEmpty()) lastDebugMsg = "Sources: ${sources.size}"
val oldCachedByFeed = loadCache().groupBy { it.feedTitle }
val metaMap = loadFeedMeta()
val metaLock = Any()
val sem = Semaphore(16)
val all = sources.map { src ->
async {
sem.withPermit {
fetchSingleFeed(src, oldCachedByFeed, metaMap, metaLock)
}
}
}.awaitAll().flatten()
val sorted = all.sortedWith(compareByDescending<Article> { it.timestamp }.thenBy { it.feedOrder })
if (sorted.isNotEmpty()) saveCache(sorted)
saveFeedMeta(metaMap)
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
val clean = line.trimStart('-', '*', ' ').trim()
val hashIdx = clean.indexOf("#")
val url = if (hashIdx != -1) clean.substring(0, hashIdx).trim() else clean
val name = if (hashIdx != -1) clean.substring(hashIdx + 1).trim() else ""
if (url.startsWith("http://") || url.startsWith("https://")) {
result.add(FeedSource(url, name, cat, order++))
}
}
return result
}
private fun isValidUtf8(bytes: ByteArray): Boolean {
return try {
Charsets.UTF_8.newDecoder()
.onMalformedInput(CodingErrorAction.REPORT)
.onUnmappableCharacter(CodingErrorAction.REPORT)
.decode(ByteBuffer.wrap(bytes))
true
} catch (_: Exception) {
false
}
}
private fun decodeBytes(bytes: ByteArray): String {
if (isValidUtf8(bytes)) {
return String(bytes, Charsets.UTF_8)
}
val head = String(bytes.take(300).toByteArray(), Charsets.ISO_8859_1).lowercase()
val charset = when {
head.contains("koi8-r") -> Charset.forName("KOI8-R")
head.contains("windows-1251") || head.contains("cp1251") -> Charset.forName("Windows-1251")
else -> Charsets.UTF_8
}
return String(bytes, charset)
}
private fun fetchSingleFeed(
src: FeedSource,
oldCachedByFeed: Map<String, List<Article>>,
metaMap: MutableMap<String, FeedMeta>,
metaLock: Any
): List<Article> {
val meta = synchronized(metaLock) { metaMap[src.url] }
val reqBuilder = Request.Builder()
.url(src.url)
.header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0")
.header("Accept", "application/rss+xml, application/xml, text/xml, /")
if (meta != null) {
if (meta.etag.isNotEmpty()) reqBuilder.header("If-None-Match", meta.etag)
if (meta.lastModified.isNotEmpty()) reqBuilder.header("If-Modified-Since", meta.lastModified)
}
val xml = runCatching {
feedClient.newCall(reqBuilder.build()).execute().use { resp ->
if (resp.code == 304 && src.customName.isNotEmpty()) {
val cached = oldCachedByFeed[src.customName]
if (!cached.isNullOrEmpty()) {
return cached.map { it.copy(category = src.category, feedOrder = src.order) }
}
}
if (!resp.isSuccessful) return emptyList()
val etag = resp.header("ETag") ?: ""
val lm = resp.header("Last-Modified") ?: ""
if (etag.isNotEmpty() || lm.isNotEmpty()) {
synchronized(metaLock) { metaMap[src.url] = FeedMeta(etag, lm) }
}
val bytes = resp.body?.source()?.apply { request(5L * 1024 * 1024) }?.buffer?.readByteArray() ?: return emptyList()
decodeBytes(bytes)
}
}.getOrNull() ?: return emptyList()
return parseRssXml(xml, src)
}
private fun parseRssXml(xml: String, src: FeedSource): List<Article> {
        val items = mutableListOf<Article>()
        runCatching {
            val cleanXml = xml.trim().replaceFirst("^\\uFEFF".toRegex(), "")
            val factory = org.xmlpull.v1.XmlPullParserFactory.newInstance().apply {
                isNamespaceAware = false
            }
            val parser = factory.newPullParser()
            parser.setInput(StringReader(cleanXml))

            var feedTitle = src.customName
            var insideEntry = false
            var currentTag = ""
            var title = ""
            var link = ""
            var guid = ""
            var pubDate = ""

            var eventType = parser.eventType
            while (eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT && items.size < 15) {
                when (eventType) {
                    org.xmlpull.v1.XmlPullParser.START_TAG -> {
                        val tag = parser.name?.lowercase() ?: ""
                        if (tag == "item" || tag == "entry") {
                            insideEntry = true
                            title = ""
                            link = ""
                            guid = ""
                            pubDate = ""
                        } else if (insideEntry) {
                            currentTag = tag
                            if (tag == "link") {
                                val href = parser.getAttributeValue(null, "href")?.trim() ?: ""
                                val rel = parser.getAttributeValue(null, "rel")?.trim() ?: ""
                                if (href.isNotEmpty() && (rel.isEmpty() || rel == "alternate")) {
                                    link = href
                                }
                            }
                        } else if (tag == "title" && feedTitle.isEmpty()) {
                            currentTag = "feed_title"
                        }
                    }
                    org.xmlpull.v1.XmlPullParser.TEXT -> {
                        val text = parser.text ?: ""
                        if (insideEntry) {
                            when (currentTag) {
                                "title" -> title += text
                                "link" -> if (link.isEmpty()) link += text
                                "guid", "id" -> guid += text
                                "pubdate", "published", "updated", "dc:date" -> pubDate += text
                            }
                        } else if (currentTag == "feed_title") {
                            feedTitle += text
                        }
                    }
                    org.xmlpull.v1.XmlPullParser.END_TAG -> {
                        val tag = parser.name?.lowercase() ?: ""
                        if (tag == "item" || tag == "entry") {
                            val finalTitle = title.trim()
                            val finalLink = link.trim().ifEmpty { guid.trim() }
                            val resolvedFeedTitle = feedTitle.trim().ifEmpty { src.url }
                            val ts = parseDate(pubDate.trim())
                            if (finalTitle.isNotEmpty() && finalLink.isNotEmpty()) {
                                items.add(Article(resolvedFeedTitle, src.category, finalTitle, finalLink, ts, ts > 0, src.order))
                            }
                            insideEntry = false
                        }
                        currentTag = ""
                    }
                }
                eventType = parser.next()
            }
        }.onFailure { e ->
            if (src.url.contains("lobster", ignoreCase = true)) {
                lastDebugMsg = "Lobster parse err: ${e.message}"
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
private fun articleCacheFile(url: String): File {
val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
val hex = digest.take(16).joinToString("") { "%02x".format(it) }
return File(articlesCacheDir, "$hex.txt")
}
suspend fun fetchReaderText(url: String): String = withContext(Dispatchers.IO) {
val cachedFile = articleCacheFile(url)
if (cachedFile.exists() && cachedFile.length() > 0) {
return@withContext cachedFile.readText()
}
runCatching {
val req = Request.Builder()
.url(url)
.header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
.build()
val html = feedClient.newCall(req).execute().use { resp ->
if (!resp.isSuccessful) return@withContext "HTTP error ${resp.code}"
val bytes = resp.body?.source()?.apply { request(5L * 1024 * 1024) }?.buffer?.readByteArray() ?: return@withContext ""
decodeBytes(bytes)
}
val parsed = Readability4J(url, html).parse()
val parsedHtml = parsed.content ?: ""
val rawHtml = if (url.contains("hn-daily") || parsedHtml.length < 450) {
html.replace(SCRIPT_STYLE_REGEX, "")
} else {
parsedHtml
}
val withLinks = LINK_TAG_REGEX.replace(rawHtml) { m ->
val href = m.groupValues[1].trim()
val label = m.groupValues[2].replace(HTML_TAG_REGEX, "").trim()
if (href.startsWith("http") && label.isNotEmpty() && label != href) "$label ($href)" else label
}
val result = android.text.Html.fromHtml(withLinks, android.text.Html.FROM_HTML_MODE_COMPACT)
.toString()
.replace(MULTI_NEWLINE_REGEX, "\n\n")
.trim()
if (result.isNotEmpty()) {
cachedFile.writeText(result)
}
result
}.getOrDefault("Failed to load article text.")
}
}
