package com.ur.reader

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

private val AmoledBlack = Color(0xFF000000)
private val AmoledDivider = Color(0xFF161616)
private val TextPrimary = Color(0xFFE6E6E6)
private val TextMuted = Color(0xFF7A7A7A)
private val TextRead = Color(0xFF4D4D4D)
private val AccentPink = Color(0xFFFF79C6)
private val AccentYellow = Color(0xFFF1FA8C)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val storage = UrStorage(this)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    background = AmoledBlack,
                    surface = AmoledBlack,
                    primary = AccentPink,
                    onPrimary = AmoledBlack,
                    secondary = AccentYellow,
                    onBackground = TextPrimary,
                    onSurface = TextPrimary
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize(), color = AmoledBlack) {
                    UrApp(storage)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UrApp(storage: UrStorage) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptics = LocalHapticFeedback.current

    var activeTab by remember { mutableIntStateOf(0) }
    val tabs = listOf("New", "Fav", "Sub", "Cfg")

    var config by remember { mutableStateOf(storage.loadConfig()) }
    var syncStatus by remember { mutableStateOf("Syncing...") }
    var isRefreshing by remember { mutableStateOf(false) }
    var allArticles by remember { mutableStateOf(storage.loadCache()) }
    var favEntries by remember { mutableStateOf(storage.loadFavEntries()) }
    var readEntries by remember { mutableStateOf(storage.loadReadEntries()) }
    var sessionReadInNew by remember { mutableStateOf<Set<String>>(emptySet()) }

    var selectedFeed by remember { mutableStateOf<String?>(null) }
    var readingArticle by remember { mutableStateOf<Article?>(null) }
    var readerText by remember { mutableStateOf("") }

    val favList = remember(favEntries) {
        favEntries.values.filterNot { it.deleted }.map { it.article }.sortedByDescending { it.timestamp }
    }
    val favLinks = remember(favList) { favList.map { it.link }.toSet() }
    val readLinks = remember(readEntries) { readEntries.filterValues { it.read }.keys }

    fun triggerSync(reloadFeedsToo: Boolean = true) {
        scope.launch {
            isRefreshing = true
            syncStatus = "Syncing..."
            syncStatus = storage.syncWebDav(config)
            favEntries = storage.loadFavEntries()
            readEntries = storage.loadReadEntries()
            sessionReadInNew = emptySet()
            if (reloadFeedsToo) {
                val fresh = storage.refreshFeeds()
                if (fresh.isNotEmpty()) allArticles = fresh
            }
            isRefreshing = false
        }
    }

    LaunchedEffect(Unit) { triggerSync(true) }

    DisposableEffect(lifecycleOwner, config) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && config.webdavUrl.isNotBlank()) {
                @Suppress("OPT_IN_USAGE")
                GlobalScope.launch(Dispatchers.IO) { storage.syncWebDav(config) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun markRead(link: String, keepVisibleInNew: Boolean = false) {
        if (!readLinks.contains(link)) {
            val now = System.currentTimeMillis() / 1000L
            readEntries = readEntries + (link to ReadEntry(read = true, updatedAt = now))
            storage.saveReadEntries(readEntries)
        }
        if (keepVisibleInNew) sessionReadInNew = sessionReadInNew + link
    }

    fun markAllRead(targetArticles: List<Article>, keepVisibleInNew: Boolean = false) {
        val now = System.currentTimeMillis() / 1000L
        var updatedRead = readEntries
        var updatedSession = sessionReadInNew
        for (art in targetArticles) {
            if (!readLinks.contains(art.link)) {
                updatedRead = updatedRead + (art.link to ReadEntry(read = true, updatedAt = now))
            }
            if (keepVisibleInNew) {
                updatedSession = updatedSession + art.link
            }
        }
        readEntries = updatedRead
        sessionReadInNew = updatedSession
        storage.saveReadEntries(readEntries)
    }

    fun markUnread(link: String) {
        if (readLinks.contains(link)) {
            val now = System.currentTimeMillis() / 1000L
            readEntries = readEntries + (link to ReadEntry(read = false, updatedAt = now))
            storage.saveReadEntries(readEntries)
        }
        sessionReadInNew = sessionReadInNew - link
    }

    fun toggleFav(art: Article) {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        val now = System.currentTimeMillis() / 1000L
        val currentlyFav = favLinks.contains(art.link)
        favEntries = favEntries + (art.link to FavEntry(article = art, deleted = currentlyFav, updatedAt = now))
        storage.saveFavEntries(favEntries)
    }

    fun openExternal(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    if (readingArticle != null) {
        val art = readingArticle!!
        val isArtFav = favLinks.contains(art.link)
        val isArtRead = readLinks.contains(art.link)
        val fullDate = remember(art.timestamp, art.hasTime) { formatDateFull(art.timestamp, art.hasTime) }
        BackHandler { readingArticle = null }

        Scaffold(
            containerColor = AmoledBlack,
            bottomBar = {
                Column(modifier = Modifier.background(AmoledBlack)) {
                    HorizontalDivider(color = AmoledDivider)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { readingArticle = null },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            border = BorderStroke(1.dp, AmoledDivider)
                        ) {
                            Text("Back", maxLines = 1, softWrap = false, fontSize = 13.sp, color = TextPrimary)
                        }
                        Button(
                            onClick = { toggleFav(art) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isArtFav) AccentYellow else AmoledBlack,
                                contentColor = if (isArtFav) AmoledBlack else TextPrimary
                            ),
                            border = BorderStroke(1.dp, if (isArtFav) AccentYellow else AmoledDivider)
                        ) {
                            Text(
                                if (isArtFav) "★ Fav" else "☆ Fav",
                                maxLines = 1,
                                softWrap = false,
                                fontSize = 13.sp,
                                fontWeight = if (isArtFav) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                        OutlinedButton(
                            onClick = { if (isArtRead) markUnread(art.link) else markRead(art.link, true) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
                            border = BorderStroke(1.dp, AmoledDivider)
                        ) {
                            Text(
                                if (isArtRead) "Unread" else "Read",
                                maxLines = 1,
                                softWrap = false,
                                fontSize = 13.sp,
                                color = if (isArtRead) AccentPink else TextPrimary
                            )
                        }
                        OutlinedButton(
                            onClick = { openExternal(art.link) },
                            modifier = Modifier.weight(1f),

contentPadding = PaddingValues(horizontal = 4.dp, vertical = 8.dp),
border = BorderStroke(1.dp, AmoledDivider)
) {
Text("Web", maxLines = 1, softWrap = false, fontSize = 13.sp, color = TextPrimary)
}
}
}
}
) { innerPadding ->
Column(
modifier = Modifier
.fillMaxSize()
.padding(innerPadding)
.padding(horizontal = 16.dp)
.verticalScroll(rememberScrollState())
) {
Spacer(Modifier.height(12.dp))
Text(art.title, fontSize = 19.sp, fontWeight = FontWeight.Bold, color = AccentPink, lineHeight = 25.sp)
Spacer(Modifier.height(6.dp))
val metaLine = if (fullDate.isNotEmpty()) "${art.feedTitle}  |  $fullDate" else art.feedTitle
Text(metaLine, fontSize = 12.sp, color = TextMuted, fontFamily = FontFamily.Monospace)
HorizontalDivider(Modifier.padding(vertical = 12.dp), color = AmoledDivider)
val annotatedReader = remember(readerText) {
                    buildAnnotatedString {
                        val urlRegex = Regex("https?://[^\\s)\\]]+")
                        var lastIdx = 0
                        for (match in urlRegex.findAll(readerText)) {
                            append(readerText.substring(lastIdx, match.range.first))
                            val url = match.value
                            withLink(
                                LinkAnnotation.Url(
                                    url = url,
                                    styles = TextLinkStyles(
                                        style = SpanStyle(color = AccentPink, textDecoration = TextDecoration.Underline)
                                    )
                                )
                            ) {
                                append(url)
                            }
                            lastIdx = match.range.last + 1
                        }
                        if (lastIdx < readerText.length) {
                            append(readerText.substring(lastIdx))
                        }
                    }
                }
                Text(annotatedReader, fontSize = 15.sp, lineHeight = 23.sp, color = TextPrimary)
Spacer(Modifier.height(24.dp))
}
}
return
}
val unreadTotal = remember(allArticles, readLinks) { allArticles.count { !readLinks.contains(it.link) } }
Scaffold(
containerColor = AmoledBlack,
bottomBar = {
Column(modifier = Modifier.background(AmoledBlack)) {
HorizontalDivider(color = AmoledDivider)
Row(
modifier = Modifier
.fillMaxWidth()
.navigationBarsPadding()
.padding(vertical = 12.dp, horizontal = 8.dp),
horizontalArrangement = Arrangement.SpaceEvenly,
verticalAlignment = Alignment.CenterVertically
) {
tabs.forEachIndexed { idx, title ->
val label = if (title == "New" && unreadTotal > 0) "New ($unreadTotal)" else title
val selected = activeTab == idx
Text(
text = label,
fontFamily = FontFamily.Monospace,
fontSize = 14.sp,
fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
color = if (selected) AccentPink else TextMuted,
modifier = Modifier
.clickable(
interactionSource = remember { MutableInteractionSource() },
indication = null
) {
if (activeTab == 0 && idx != 0) sessionReadInNew = emptySet()
activeTab = idx
selectedFeed = null
}
.padding(horizontal = 12.dp, vertical = 4.dp)
)
}
}
}
}
) { padding ->
Box(modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 12.dp)) {
when (tabs[activeTab]) {
"New" -> {
val visibleNew = remember(allArticles, readLinks, sessionReadInNew) {
allArticles.filter { !readLinks.contains(it.link) || sessionReadInNew.contains(it.link) }
}
val hasGrayItems = remember(sessionReadInNew, readLinks) {
sessionReadInNew.any { readLinks.contains(it) }
}
Column(modifier = Modifier.fillMaxSize()) {
if (hasGrayItems) {
Row(
modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
horizontalArrangement = Arrangement.End
) {
Text(
"Clear read",
color = AccentPink,
fontFamily = FontFamily.Monospace,
fontSize = 12.sp,
modifier = Modifier.clickable { sessionReadInNew = emptySet() }.padding(4.dp)
)
}
}
PullToRefreshBox(
isRefreshing = isRefreshing,
onRefresh = { triggerSync(true) },
modifier = Modifier.weight(1f)
) {
ArticleList(
articles = visibleNew,
favLinks = favLinks,
readLinks = readLinks,
showReadMark = true,
removeOnReadSwipe = false,
onOpenReader = { art ->
markRead(art.link, keepVisibleInNew = true)
if (art.link.contains("youtube.com") || art.link.contains("youtu.be")) openExternal(art.link)
else {
readingArticle = art
readerText = "Loading..."
scope.launch { readerText = storage.fetchReaderText(art.link) }
}
},
onToggleFav = { toggleFav(it) },
onToggleRead = { art ->
if (readLinks.contains(art.link)) markUnread(art.link)
else markRead(art.link, keepVisibleInNew = true)
}
)
}
}
}
"Fav" -> {
ArticleList(
articles = favList,
favLinks = favLinks,
readLinks = emptySet(),
showReadMark = false,
removeOnReadSwipe = true,
onOpenReader = { art ->
readingArticle = art
readerText = "Loading..."
scope.launch { readerText = storage.fetchReaderText(art.link) }
},
onToggleFav = { toggleFav(it) },
onToggleRead = { toggleFav(it) }
)
}
"Sub" -> {
if (selectedFeed == null) {
val feeds = remember(allArticles) {
allArticles.distinctBy { it.feedTitle }.sortedBy { it.feedOrder }
}
LazyColumn(modifier = Modifier.fillMaxSize()) {
var lastCat = ""
items(feeds, key = { it.feedTitle }) { f ->
if (f.category.isNotEmpty() && f.category != lastCat) {
lastCat = f.category
Text(
"## ${f.category}",
color = AccentPink,
fontFamily = FontFamily.Monospace,
fontWeight = FontWeight.Bold,
modifier = Modifier.padding(top = 16.dp, bottom = 6.dp)
)
}
val totalCount = allArticles.count { it.feedTitle == f.feedTitle }
val unreadCount = allArticles.count { it.feedTitle == f.feedTitle && !readLinks.contains(it.link) }
Row(
modifier = Modifier.fillMaxWidth().clickable { selectedFeed = f.feedTitle }.padding(vertical = 9.dp),
horizontalArrangement = Arrangement.SpaceBetween
) {
Text(
f.feedTitle,
fontFamily = FontFamily.Monospace,
fontSize = 14.sp,
color = if (unreadCount > 0) TextPrimary else TextRead,
maxLines = 1,
overflow = TextOverflow.Ellipsis,
modifier = Modifier.weight(1f).padding(end = 8.dp)
)
Text(
"($unreadCount/$totalCount)",
color = if (unreadCount > 0) TextMuted else TextRead,
fontFamily = FontFamily.Monospace,
fontSize = 13.sp
)
}
}
}
} else {
BackHandler { selectedFeed = null }
Column(modifier = Modifier.fillMaxSize()) {
Text(
"<- $selectedFeed",
color = AccentPink,
fontFamily = FontFamily.Monospace,
modifier = Modifier.clickable { selectedFeed = null }.padding(vertical = 10.dp)
)
val feedItems = remember(allArticles, selectedFeed) {
allArticles.filter { it.feedTitle == selectedFeed }
}
ArticleList(
articles = feedItems,
favLinks = favLinks,
readLinks = readLinks,
showReadMark = true,
removeOnReadSwipe = false,
onOpenReader = { art ->
markRead(art.link, keepVisibleInNew = false)
readingArticle = art
readerText = "Loading..."
scope.launch { readerText = storage.fetchReaderText(art.link) }
},
onToggleFav = { toggleFav(it) },
onToggleRead = { if (readLinks.contains(it.link)) markUnread(it.link) else markRead(it.link) }
)
}
}
}
"Cfg" -> {
var urlInput by remember { mutableStateOf(config.webdavUrl) }
var userInput by remember { mutableStateOf(config.webdavUser) }
var passInput by remember { mutableStateOf(config.webdavPass) }
Column(modifier = Modifier.fillMaxSize().padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
Text("WebDAV Sync", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = AccentPink)
Text("Status: $syncStatus", fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = TextMuted)
OutlinedTextField(value = urlInput, onValueChange = { urlInput = it }, label = { Text("WebDAV URL") }, modifier = Modifier.fillMaxWidth())
OutlinedTextField(value = userInput, onValueChange = { userInput = it }, label = { Text("Email / User") }, modifier = Modifier.fillMaxWidth())
OutlinedTextField(value = passInput, onValueChange = { passInput = it }, label = { Text("App Password") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
Button(
onClick = { config = Config(urlInput, userInput, passInput); storage.saveConfig(config); triggerSync(true) },
colors = ButtonDefaults.buttonColors(containerColor = AccentPink, contentColor = AmoledBlack)
) { Text("Save & Sync", fontWeight = FontWeight.Bold) }
OutlinedButton(
onClick = { triggerSync(false) },
border = BorderStroke(1.dp, AmoledDivider)
) { Text("Sync Now", color = TextPrimary) }
}
}
}
}
}
}
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArticleList(
articles: List<Article>,
favLinks: Set<String>,
readLinks: Set<String>,
showReadMark: Boolean,
removeOnReadSwipe: Boolean,
onOpenReader: (Article) -> Unit,
onToggleFav: (Article) -> Unit,
onToggleRead: (Article) -> Unit
) {
if (articles.isEmpty()) {
Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
Text("No articles", color = TextMuted, fontFamily = FontFamily.Monospace)
}
return
}
LazyColumn(modifier = Modifier.fillMaxSize()) {
items(articles, key = { it.link + it.feedTitle }, contentType = { "article" }) { art ->
val isFav = favLinks.contains(art.link)
val isRead = showReadMark && readLinks.contains(art.link)
val dateStr = remember(art.timestamp, art.hasTime) { formatDateShort(art.timestamp, art.hasTime) }
val currentOnToggleRead by rememberUpdatedState(onToggleRead)
val currentOnToggleFav by rememberUpdatedState(onToggleFav)
val dismissState = rememberSwipeToDismissBoxState(
positionalThreshold = { it * 0.25f },
confirmValueChange = { value ->
when (value) {
SwipeToDismissBoxValue.EndToStart -> {
currentOnToggleRead(art)
removeOnReadSwipe
}
SwipeToDismissBoxValue.StartToEnd -> {
currentOnToggleFav(art)
false
}
else -> false
}
}
)
SwipeToDismissBox(
state = dismissState,
backgroundContent = {
val dir = dismissState.dismissDirection
if (dir != SwipeToDismissBoxValue.Settled) {
val isStart = dir == SwipeToDismissBoxValue.StartToEnd
val align = if (isStart) Alignment.CenterStart else Alignment.CenterEnd
val label = if (isStart) {
if (isFav) "Unfav" else "Fav"
} else if (removeOnReadSwipe) {
"Remove"
} else {
if (isRead) "Unread" else "Read"
}
val color = if (isStart) AccentYellow else AccentPink
Box(
modifier = Modifier.fillMaxSize().background(AmoledBlack).padding(horizontal = 16.dp),
contentAlignment = align
) {
Text(label, color = color, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
}
}
}
) {
Column(
modifier = Modifier
.fillMaxWidth()
.background(AmoledBlack)
.clickable { onOpenReader(art) }
.padding(vertical = 10.dp)
) {
Row(verticalAlignment = Alignment.CenterVertically) {
if (dateStr.isNotEmpty()) Text("$dateStr  ", color = TextMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
if (isFav) Text("★ ", color = AccentYellow, fontSize = 12.sp, fontWeight = FontWeight.Bold)
if (isRead) Text("[v] ", color = TextRead, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
Text(art.feedTitle, color = if (isRead) TextRead else TextMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
}
Spacer(Modifier.height(3.dp))
Text(
art.title,
fontSize = 14.sp,
lineHeight = 19.sp,
color = if (isRead) TextRead else TextPrimary
)
}
}
HorizontalDivider(color = AmoledDivider)
}
}
}
fun formatDateShort(ts: Long, hasTime: Boolean): String {
if (!hasTime || ts <= 100000L) return ""
val date = Date(ts * 1000L)
val now = Calendar.getInstance()
val cal = Calendar.getInstance().apply { time = date }
val fmt = if (now.get(Calendar.YEAR) == cal.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)) SimpleDateFormat("HH:mm", Locale.ENGLISH) else SimpleDateFormat("dd MMM", Locale.ENGLISH)
return fmt.format(date)
}
fun formatDateFull(ts: Long, hasTime: Boolean): String {
if (!hasTime || ts <= 100000L) return ""
return SimpleDateFormat("dd MMM yyyy HH:mm", Locale.ENGLISH).format(Date(ts * 1000L))
}
