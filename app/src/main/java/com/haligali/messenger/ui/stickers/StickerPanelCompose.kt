package com.haligali.messenger.ui.stickers

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.rememberLottieComposition
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import com.airbnb.lottie.compose.LottieAnimation
import com.haligali.messenger.util.StickerStore
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

object Graphite {
    val Bg = Color(0xFF1C1C1E)
    val Surface = Color(0xFF2C2C2E)
    val SurfaceHigh = Color(0xFF3A3A3C)
    val Border = Color(0xFF48484A)
    val TextPrimary = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFFEBEBF5).copy(alpha = 0.6f)
    val TextMuted = Color(0xFFEBEBF5).copy(alpha = 0.3f)
    val Accent = Color(0xFF0A84FF)
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun StickerPanelCompose(
    context: Context = LocalContext.current,
    userId: String? = null,
    onEmojiSelected: (String) -> Unit = {},
    onStickerSelected: (StickerItem) -> Unit = {},
    onAddPack: (String) -> Unit = {},
    onGifSelected: (String) -> Unit = {},
    onSearch: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val pagerState = rememberPagerState(pageCount = { 3 })
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }
    var previewSticker by remember { mutableStateOf<StickerItem?>(null) }
    // Reduced motion: check system animation scale
    val reducedMotion = remember {
        try {
            android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (e: Exception) { false }
    }
    // Emoji suggestions: show when user types in search
    val suggestions = remember(searchQuery) {
        if (searchQuery.length < 2) emptyList()
        else emojiByKeyword(searchQuery).take(5)
    }

    Column(modifier = modifier.fillMaxWidth().background(Graphite.Bg)) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it; onSearch(it) },
            placeholder = { Text("Search emoji, stickers, GIFs", color = Graphite.TextMuted) },
            modifier = Modifier.fillMaxWidth().height(44.dp).padding(horizontal = 8.dp, vertical = 4.dp),
            singleLine = true,
            shape = RoundedCornerShape(22.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Graphite.SurfaceHigh,
                unfocusedBorderColor = Graphite.SurfaceHigh,
                focusedContainerColor = Graphite.Surface,
                unfocusedContainerColor = Graphite.Surface
            )
        )

        // Emoji suggestions row
        if (suggestions.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                suggestions.forEach { emoji ->
                    Text(
                        text = emoji,
                        fontSize = 24.sp,
                        modifier = Modifier
                            .background(Graphite.Surface, RoundedCornerShape(8.dp))
                            .semantics { contentDescription = emoji; role = Role.Button }
                            .clickable { onEmojiSelected(emoji) }
                            .padding(8.dp)
                    )
                }
            }
        }

        TabRow(
            selectedTabIndex = pagerState.currentPage,
            containerColor = Graphite.Bg,
            contentColor = Graphite.TextPrimary,
            divider = {}
        ) {
            listOf("Emoji", "GIF", "Stickers").forEachIndexed { index, title ->
                Tab(
                    selected = pagerState.currentPage == index,
                    onClick = { scope.launch { if (reducedMotion) pagerState.scrollToPage(index) else pagerState.animateScrollToPage(index) } },
                    modifier = Modifier.semantics { contentDescription = title },
                    text = { Text(title, fontSize = 14.sp, color = if (pagerState.currentPage == index) Graphite.Accent else Graphite.TextSecondary) }
                )
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth().weight(1f)
        ) { page ->
            when (page) {
                0 -> EmojiTab(onEmojiSelected = onEmojiSelected)
                1 -> GifTab(onGifSelected = onGifSelected)
                2 -> StickersTab(context, userId = userId, reducedMotion = reducedMotion, onStickerSelected = onStickerSelected, onPreview = { previewSticker = it }, onAddPack = onAddPack)
            }
        }

        if (previewSticker != null) {
            ModalBottomSheet(onDismissRequest = { previewSticker = null }) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    if (previewSticker!!.url != null && previewSticker!!.url!!.isNotEmpty()) {
                        AsyncImage(
                            model = previewSticker!!.url,
                            contentDescription = previewSticker!!.name,
                            modifier = Modifier.size(160.dp)
                        )
                    } else {
                        Text(previewSticker!!.name, fontSize = 48.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(previewSticker!!.name, color = Graphite.TextPrimary, fontSize = 16.sp)
                    Text(previewSticker!!.packId ?: "", color = Graphite.TextSecondary, fontSize = 12.sp)
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = {
                            onStickerSelected(previewSticker!!)
                            previewSticker = null
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Graphite.Accent)
                    ) {
                        Text("Send", color = Color.White)
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
}

@Composable
private fun EmojiTab(reducedMotion: Boolean = false, onEmojiSelected: (String) -> Unit) {
    val sections = listOf("Recent", "Favorites", "Smileys", "People", "Animals", "Food", "Travel", "Objects", "Symbols")
    SwipeableSections(sections = sections, reducedMotion = reducedMotion) { section ->
        when (section) {
            "Recent" -> EmojiGrid(emojiList = recentEmojis, onEmojiSelected = onEmojiSelected)
            "Favorites" -> EmojiGrid(emojiList = favoriteEmojis, onEmojiSelected = onEmojiSelected)
            else -> EmojiGrid(emojiList = emojiByCategory(section), onEmojiSelected = onEmojiSelected)
        }
    }
}

@Composable
private fun GifTab(reducedMotion: Boolean = false, onGifSelected: (String) -> Unit) {
    val sections = listOf("Trending", "Recent", "Favorites")
    SwipeableSections(sections = sections, reducedMotion = reducedMotion) { section ->
        GifGrid(section = section, onGifSelected = onGifSelected)
    }
}

@Composable
private fun StickersTab(context: Context, userId: String? = null, reducedMotion: Boolean = false, onStickerSelected: (StickerItem) -> Unit, onPreview: (StickerItem) -> Unit = {}, onAddPack: (String) -> Unit = {}) {
    val packsVersion = StickerStore.packsVersion
    val packs = remember(packsVersion) { StickerStore.packs(context) }
    var recentPackIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var favoritePackIds by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(userId) {
        try {
            recentPackIds = withContext(Dispatchers.IO) { StickerStore.fetchRecentPackIds(userId) }
            favoritePackIds = withContext(Dispatchers.IO) { StickerStore.fetchFavoritePackIds(userId) }
        } catch (e: Exception) { }
    }
    val recentPacks = remember(recentPackIds, packs) { recentPackIds.mapNotNull { id -> packs.find { it.id == id } } }
    val favoritePacks = remember(favoritePackIds, packs) { favoritePackIds.mapNotNull { id -> packs.find { it.id == id } } }
    val sections = remember(packs, recentPackIds, favoritePackIds) {
        val s = mutableListOf<String>()
        if (recentPacks.isNotEmpty()) s.add("Recent")
        if (favoritePacks.isNotEmpty()) s.add("Favorites")
        packs.forEach { s.add(it.name) }
        s.add("Trending")
        s
    }
    SwipeableSections(sections = sections, reducedMotion = reducedMotion) { section ->
        when (section) {
            "Recent" -> {
                if (recentPacks.isEmpty()) {
                    Box(Modifier.fillMaxSize().background(Graphite.Bg), contentAlignment = Alignment.Center) { Text("No recent", color = Graphite.TextMuted) }
                } else {
                    Column(Modifier.fillMaxSize().background(Graphite.Bg)) {
                        recentPacks.forEach { pack ->
                            Text(pack.name, color = Graphite.TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(start = 8.dp, top = 4.dp))
                            StickerGridFromPack(pack = pack, onStickerSelected = onStickerSelected, onPreview = onPreview)
                        }
                    }
                }
            }
            "Favorites" -> {
                if (favoritePacks.isEmpty()) {
                    Box(Modifier.fillMaxSize().background(Graphite.Bg), contentAlignment = Alignment.Center) { Text("No favorites", color = Graphite.TextMuted) }
                } else {
                    Column(Modifier.fillMaxSize().background(Graphite.Bg)) {
                        favoritePacks.forEach { pack ->
                            Text(pack.name, color = Graphite.TextSecondary, fontSize = 11.sp, modifier = Modifier.padding(start = 8.dp, top = 4.dp))
                            StickerGridFromPack(pack = pack, onStickerSelected = onStickerSelected, onPreview = onPreview)
                        }
                    }
                }
            }
            "Trending" -> TrendingPacks(onAddPack = onAddPack)
            else -> {
                val pack = packs.find { it.name == section }
                if (pack != null) {
                    StickerGridFromPack(pack = pack, onStickerSelected = onStickerSelected, onPreview = onPreview)
                } else {
                    Box(Modifier.fillMaxSize().background(Graphite.Bg), contentAlignment = Alignment.Center) {
                        Text("No stickers", color = Graphite.TextMuted)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SwipeableSections(
    sections: List<String>,
    reducedMotion: Boolean = false,
    content: @Composable (String) -> Unit
) {
    val pagerState = rememberPagerState(pageCount = { sections.size })
    val scope = rememberCoroutineScope()

    Column {
        ScrollableTabRow(
            selectedTabIndex = pagerState.currentPage,
            containerColor = Graphite.Bg,
            contentColor = Graphite.TextPrimary,
            edgePadding = 8.dp,
            divider = {}
        ) {
            sections.forEachIndexed { index, title ->
                Tab(
                    selected = pagerState.currentPage == index,
                    onClick = { scope.launch { if (reducedMotion) pagerState.scrollToPage(index) else pagerState.animateScrollToPage(index) } },
                    modifier = Modifier.semantics { contentDescription = title },
                    text = { Text(title, fontSize = 12.sp, color = if (pagerState.currentPage == index) Graphite.Accent else Graphite.TextSecondary) }
                )
            }
        }

        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f)
        ) { page ->
            content(sections[page])
        }
    }
}

@Composable
private fun EmojiGrid(emojiList: List<String>, onEmojiSelected: (String) -> Unit) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(8),
        modifier = Modifier.fillMaxSize().background(Graphite.Bg),
        contentPadding = PaddingValues(4.dp)
    ) {
        items(emojiList) { emoji ->
            Text(
                text = emoji,
                fontSize = 24.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .aspectRatio(1f)
                    .semantics { contentDescription = emoji; role = Role.Button }
                    .clickable { onEmojiSelected(emoji) }
                    .padding(2.dp)
            )
        }
    }
}

@Composable
private fun GifGrid(section: String, onGifSelected: (String) -> Unit) {
    Box(modifier = Modifier.fillMaxSize().background(Graphite.Bg), contentAlignment = Alignment.Center) {
        Text("GIF $section", color = Graphite.TextMuted)
    }
}

@Composable
private fun TgsSticker(url: String, modifier: Modifier = Modifier) {
    var json by remember(url) { mutableStateOf<String?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url) {
        try {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                java.net.URL(url).readBytes()
            }
            val decompressed = if (url.endsWith(".tgs")) {
                GZIPInputStream(ByteArrayInputStream(bytes)).readBytes()
            } else bytes
            json = String(decompressed, Charsets.UTF_8)
        } catch (e: Exception) {
            failed = true
        }
    }
    if (failed) {
        Text("🎬", fontSize = 24.sp, modifier = modifier)
    } else if (json != null) {
        val composition by rememberLottieComposition(LottieCompositionSpec.JsonString(json!!))
        LottieAnimation(composition = composition, modifier = modifier)
    } else {
        CircularProgressIndicator(modifier = modifier.size(24.dp), color = Graphite.TextMuted, strokeWidth = 2.dp)
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun StickerGridFromPack(pack: StickerStore.Pack, onStickerSelected: (StickerItem) -> Unit, onPreview: (StickerItem) -> Unit = {}) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        modifier = Modifier.fillMaxSize().background(Graphite.Bg),
        contentPadding = PaddingValues(4.dp)
    ) {
        items(pack.items) { sticker ->
            val item = StickerItem(sticker.name ?: "", sticker.name ?: "", sticker.url, pack.name, pack.items.indexOf(sticker), sticker.type == "video")
            Box(
                modifier = Modifier
                    .aspectRatio(1f)
                    .semantics { contentDescription = sticker.name ?: "sticker" }
                    .combinedClickable(
                        onClick = { onStickerSelected(item) },
                        onLongClick = { onPreview(item) }
                    )
                    .padding(4.dp),
                contentAlignment = Alignment.Center
            ) {
                if (sticker.type == "emoji") {
                    Text(sticker.value ?: "", fontSize = 32.sp)
                } else if (sticker.url != null && sticker.url.isNotEmpty() && (sticker.url.endsWith(".tgs") || sticker.type == "video")) {
                    // TGS animated sticker via Lottie (gunzip + JSON)
                    TgsSticker(url = sticker.url, modifier = Modifier.fillMaxSize().padding(4.dp))
                } else if (sticker.url != null && sticker.url.isNotEmpty()) {
                    AsyncImage(
                        model = sticker.url,
                        contentDescription = sticker.name,
                        modifier = Modifier.fillMaxSize().padding(4.dp)
                    )
                } else {
                    Text(sticker.name ?: "📦", fontSize = 12.sp, color = Graphite.TextSecondary)
                }
            }
        }
    }
}

@Composable
private fun TrendingPacks(onAddPack: (String) -> Unit = {}) {
    var catalog by remember { mutableStateOf<List<Array<String>>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        try {
            catalog = withContext(Dispatchers.IO) { com.haligali.messenger.util.StickerStore.fetchPackCatalog() }
        } catch (e: Exception) { }
        loading = false
    }
    if (loading) {
        Box(Modifier.fillMaxSize().background(Graphite.Bg), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Graphite.TextMuted)
        }
        return
    }
    if (catalog.isEmpty()) {
        Box(Modifier.fillMaxSize().background(Graphite.Bg), contentAlignment = Alignment.Center) {
            Text("No trending packs", color = Graphite.TextMuted)
        }
        return
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = Modifier.fillMaxSize().background(Graphite.Bg),
        contentPadding = PaddingValues(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(catalog) { row ->
            val id = row.getOrElse(0) { "" }
            val name = row.getOrElse(1) { "Pack" }
            val desc = row.getOrElse(2) { "" }
            val installs = row.getOrElse(3) { "0" }
            Column(
                modifier = Modifier
                    .background(Graphite.Surface, RoundedCornerShape(12.dp))
                    .padding(12.dp)
            ) {
                Text(name, color = Graphite.TextPrimary, fontSize = 14.sp, maxLines = 1, modifier = Modifier.semantics { contentDescription = name })
                if (desc.isNotEmpty()) Text(desc, color = Graphite.TextSecondary, fontSize = 11.sp, maxLines = 2)
                Text("$installs installs", color = Graphite.TextMuted, fontSize = 10.sp)
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { onAddPack(id) },
                    colors = ButtonDefaults.buttonColors(containerColor = Graphite.Accent),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Add $name" }
                ) { Text("Add", color = Color.White, fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun StickerGridFromPacks(packs: List<StickerStore.Pack>, onStickerSelected: (StickerItem) -> Unit) {
    Box(modifier = Modifier.fillMaxSize().background(Graphite.Bg), contentAlignment = Alignment.Center) {
        Text("Coming soon", color = Graphite.TextMuted)
    }
}

data class StickerItem(
    val id: String,
    val name: String,
    val url: String?,
    val packId: String?,
    val index: Int = 0,
    val isAnimated: Boolean = false
)

private val recentEmojis = listOf("😀", "😂", "❤️", "👍", "🔥", "😍", "🎉", "🤔", "😎", "😭")
private val favoriteEmojis = listOf("❤️", "🔥", "👍", "😍")
private fun emojiByKeyword(query: String): List<String> {
    val q = query.lowercase()
    val map = mapOf(
        "smile" to listOf("😀", "😃", "😄", "😁", "😆"),
        "heart" to listOf("❤️", "🧡", "💛", "💚", "💙"),
        "fire" to listOf("🔥", "✨", "💫", "⭐", "🌟"),
        "laugh" to listOf("😂", "🤣", "😆", "😅", "😄"),
        "cry" to listOf("😭", "😢", "😥", "😰", "😱"),
        "thumbs" to listOf("👍", "👎", "👏", "🙌", "🤝"),
        "party" to listOf("🎉", "🎊", "🥳", "🎈", "🎁"),
        "food" to listOf("🍎", "🍕", "🍔", "🍟", "🌭"),
        "animal" to listOf("🐶", "🐱", "🐭", "🐹", "🐰"),
        "travel" to listOf("✈️", "🚗", "🚀", "🚂", "🚢")
    )
    for ((key, emojis) in map) {
        if (key.contains(q) || q.contains(key)) return emojis
    }
    return emptyList()
}

private fun emojiByCategory(category: String): List<String> = when (category) {
    "Smileys" -> listOf("😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂", "🙂", "🙃")
    "People" -> listOf("👋", "🤚", "🖐️", "✋", "🖖", "👌", "🤌", "🤏", "✌️", "🤞")
    "Animals" -> listOf("🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼", "🐨", "🐯")
    "Food" -> listOf("🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓", "🫐", "🍈")
    "Travel" -> listOf("✈️", "🚀", "🚁", "🚂", "🚃", "🚄", "🚅", "🚆", "🚇", "🚊")
    "Objects" -> listOf("⌚", "📱", "💻", "⌨️", "🖥️", "🖨️", "🖱️", "🖲️", "💾", "💿")
    "Symbols" -> listOf("❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "🤎", "💔")
    else -> emptyList()
}
