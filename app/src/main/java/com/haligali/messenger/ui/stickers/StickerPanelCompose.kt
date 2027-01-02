package com.haligali.messenger.ui.stickers

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.rememberLottieComposition
import com.haligali.messenger.R
import com.haligali.messenger.util.PickerRecent
import com.haligali.messenger.util.StickerStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * Hydra emoji & sticker panel (Telegram-style bottom sheet content).
 *
 * <p>Layout: drag handle, search + "Create" pill, two tabs (Emoji | Stickers)
 * and a swipeable pager of section chips. Everything is drawn with the app's
 * hg_* theme tokens so it follows the light/dark theme. Section data comes
 * from [StickerStore] (installed packs, server sync, catalog) and
 * [PickerRecent] (recent emoji, per-item favorites).</p>
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StickerPanelCompose(
    context: Context = LocalContext.current,
    userId: String? = null,
    onEmojiSelected: (String) -> Unit = {},
    onStickerSelected: (StickerItem) -> Unit = {},
    onCreatePack: () -> Unit = {},
    onSharePack: (String) -> Unit = {},
    onAddPack: (String) -> Unit = {},
    onRemovePack: (String) -> Unit = {},
    onSearch: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val bg = colorResource(R.color.hg_surface)
    val surface2 = colorResource(R.color.hg_surface_2)
    val textColor = colorResource(R.color.hg_text)
    val textSecondary = colorResource(R.color.hg_text_2)
    val accent = colorResource(R.color.hg_primary)
    val accentText = colorResource(R.color.hg_primary_text)
    val primaryContainer = colorResource(R.color.hg_primary_container)

    val scope = rememberCoroutineScope()
    var selectedTab by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }

    val onAtTop: (Boolean) -> Unit = { v ->
        ComposePickerBridge.setContentAtTop(v)
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
            .background(bg)
    ) {
        // Drag handle: visual affordance for the swipe-down gesture handled by
        // the activity (panel translates down and closes past a threshold).
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(20.dp)
                .padding(top = 8.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            Box(
                modifier = Modifier
                    .width(38.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(colorResource(R.color.hg_outline))
                    .semantics { contentDescription = "collapse" }
            )
        }

        // Search pill + Create pill.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(RoundedCornerShape(21.dp))
                    .background(surface2)
                    .padding(start = 12.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "⌕",
                    color = textSecondary,
                    fontSize = 18.sp,
                    modifier = Modifier.padding(end = 6.dp)
                )
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text(
                            text = stringResource(R.string.picker_search_hint),
                            color = textSecondary,
                            fontSize = 15.sp,
                            maxLines = 1
                        )
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it; onSearch(it) },
                        singleLine = true,
                        textStyle = TextStyle(color = textColor, fontSize = 15.sp),
                        cursorBrush = SolidColor(accent),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (query.isNotEmpty()) {
                    Text(
                        text = "✕",
                        color = textSecondary,
                        fontSize = 15.sp,
                        modifier = Modifier
                            .clip(CircleShape)
                            .clickable { query = ""; onSearch("") }
                            .padding(4.dp)
                            .semantics { contentDescription = "clear search" }
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Row(
                modifier = Modifier
                    .height(42.dp)
                    .clip(RoundedCornerShape(21.dp))
                    .background(primaryContainer)
                    .clickable(role = Role.Button) { onCreatePack() }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "＋", color = accentText, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.picker_create),
                    color = accentText,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        if (query.isNotBlank()) {
            SearchResults(
                context = context,
                query = query,
                emojiMode = selectedTab == 0,
                userId = userId,
                onEmojiSelected = onEmojiSelected,
                onStickerSelected = onStickerSelected,
                onAtTop = onAtTop,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        } else {
            when (selectedTab) {
                0 -> EmojiTab(
                    context = context,
                    userId = userId,
                    onEmojiSelected = onEmojiSelected,
                    onAtTop = onAtTop,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
                else -> StickersTab(
                    context = context,
                    userId = userId,
                    scope = scope,
                    onStickerSelected = onStickerSelected,
                    onSharePack = onSharePack,
                    onAddPack = onAddPack,
                    onRemovePack = onRemovePack,
                    onAtTop = onAtTop,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
        }

        // Tabs: segmented pill row in the app style.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 8.dp)
                .height(44.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(surface2)
                .padding(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val tabs = listOf(stringResource(R.string.emoji), stringResource(R.string.stickers))
            tabs.forEachIndexed { index, title ->
                val selected = selectedTab == index
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(18.dp))
                        .background(if (selected) primaryContainer else Color.Transparent)
                        .clickable(role = Role.Tab) {
                            selectedTab = index
                        }
                        .semantics { contentDescription = title },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title,
                        color = if (selected) accentText else textSecondary,
                        fontSize = 14.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- helpers

@Composable
private fun rememberAtTopReporter(state: LazyGridState, onAtTop: (Boolean) -> Unit) {
    LaunchedEffect(state) {
        snapshotFlow {
            state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0
        }.collect { onAtTop(it) }
    }
}

@Composable
private fun ChipRow(
    chips: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    selectedColor: Color,
    selectedText: Color,
    normalText: Color
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        items(chips.size) { index ->
            val selected = index == selectedIndex
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) selectedColor else Color.Transparent)
                    .clickable(role = Role.Tab) { onSelect(index) }
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .semantics { contentDescription = chips[index] },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = chips[index],
                    color = if (selected) selectedText else normalText,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1
                )
            }
        }
    }
}

// ---------------------------------------------------------------- Emoji tab

private sealed class EmojiCell {
    data class Unicode(val emoji: String) : EmojiCell()
    data class Custom(val pack: StickerStore.Pack, val index: Int, val sticker: StickerStore.Sticker) : EmojiCell()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EmojiTab(
    context: Context,
    userId: String?,
    onEmojiSelected: (String) -> Unit,
    onAtTop: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = colorResource(R.color.hg_surface)
    val textSecondary = colorResource(R.color.hg_text_2)
    val accentText = colorResource(R.color.hg_primary_text)
    val accent = colorResource(R.color.hg_primary)
    val primaryContainer = colorResource(R.color.hg_primary_container)
    val scope = rememberCoroutineScope()

    // Installed custom-emoji packs (explicit emoji type or glyph-only packs).
    val packs = remember(StickerStore.packsVersion) { StickerStore.packs(context) }
    val emojiPacks = remember(packs) { packs.filter { StickerStore.isEmojiPack(it) && !it.builtIn } }

    val sections = remember(emojiPacks) {
        val s = mutableListOf(EMOJI_RECENT, EMOJI_ALL)
        emojiPacks.forEach { s.add("pack:" + it.name) }
        s
    }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { sections.size })
    val chips = remember(sections) {
        sections.map {
            when {
                it == EMOJI_RECENT -> context.getString(R.string.picker_frequent)
                it == EMOJI_ALL -> context.getString(R.string.picker_all_emoji)
                it.startsWith("pack:") -> it.removePrefix("pack:")
                else -> it
            }
        }
    }

    Column(modifier = modifier.background(bg)) {
        ChipRow(
            chips = chips,
            selectedIndex = pagerState.currentPage,
            onSelect = { idx -> scope.launch { pagerState.animateScrollToPage(idx) } },
            selectedColor = primaryContainer,
            selectedText = accentText,
            normalText = textSecondary
        )
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth().weight(1f)
        ) { page ->
            val section = sections.getOrElse(page) { EMOJI_RECENT }
            when {
                section == EMOJI_RECENT -> {
                    val items = remember(packs, StickerStore.packsVersion) {
                        buildRecentEmojiItems(context, emojiPacks)
                    }
                    EmojiGrid(
                        items = items,
                        onAtTop = onAtTop,
                        onPick = { cell ->
                            when (cell) {
                                is EmojiCell.Unicode -> {
                                    PickerRecent.recordEmoji(context, cell.emoji)
                                    onEmojiSelected(cell.emoji)
                                }
                                is EmojiCell.Custom -> {
                                    PickerRecent.recordCustomEmoji(context, cell.pack.name, cell.index)
                                    onEmojiSelected(StickerStore.emojiToken(cell.pack, cell.index, cell.sticker))
                                }
                            }
                        }
                    )
                }
                section == EMOJI_ALL -> {
                    val items = remember {
                        // Hide emoji that the device font cannot draw (tofu boxes).
                        val paint = android.graphics.Paint()
                        PICKER_EMOJIS.filter { paint.hasGlyph(it) }.map { EmojiCell.Unicode(it) }
                    }
                    EmojiGrid(
                        items = items,
                        onAtTop = onAtTop,
                        onPick = { cell ->
                            if (cell is EmojiCell.Unicode) {
                                PickerRecent.recordEmoji(context, cell.emoji)
                                onEmojiSelected(cell.emoji)
                            }
                        }
                    )
                }
                else -> {
                    val name = section.removePrefix("pack:")
                    val pack = emojiPacks.find { it.name == name }
                    if (pack == null) {
                        EmptyState(textSecondary, onAtTop = onAtTop)
                    } else {
                        CustomEmojiPackPage(
                            context = context,
                            pack = pack,
                            onAtTop = onAtTop,
                            onPick = { index, sticker ->
                                PickerRecent.recordCustomEmoji(context, pack.name, index)
                                onEmojiSelected(StickerStore.emojiToken(pack, index, sticker))
                            }
                        )
                    }
                }
            }
        }
    }
}

private fun buildRecentEmojiItems(context: Context, emojiPacks: List<StickerStore.Pack>): List<EmojiCell> {
    val out = ArrayList<EmojiCell>()
    for (key in PickerRecent.emojiKeys(context)) {
        if (out.size >= 32) break
        if (key.startsWith("u\u0001")) {
            val e = key.substring(2)
            if (e.isNotEmpty()) out.add(EmojiCell.Unicode(e))
        } else if (key.startsWith("e\u0001")) {
            val parts = key.split("\u0001", limit = -1)
            if (parts.size != 3) continue
            val idx = parts[2].toIntOrNull() ?: continue
            val pack = emojiPacks.find { it.name == parts[1] } ?: continue
            if (idx in pack.items.indices && pack.items[idx] != null) {
                out.add(EmojiCell.Custom(pack, idx, pack.items[idx]))
            }
        }
    }
    if (out.isEmpty()) {
        val paint = android.graphics.Paint()
        for (e in DEFAULT_FREQUENT_EMOJI) {
            if (paint.hasGlyph(e)) out.add(EmojiCell.Unicode(e))
        }
    }
    return out
}

@Composable
private fun EmojiGrid(
    items: List<EmojiCell>,
    onAtTop: (Boolean) -> Unit,
    onPick: (EmojiCell) -> Unit
) {
    val context = LocalContext.current
    val gridState = rememberLazyGridState()
    rememberAtTopReporter(gridState, onAtTop)
    LazyVerticalGrid(
        columns = GridCells.Fixed(8),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
    ) {
        items(items.size, key = { i ->
            val c = items.getOrElse(i) { null }
            when (c) {
                is EmojiCell.Unicode -> "u:" + c.emoji
                is EmojiCell.Custom -> "c:" + c.pack.name + ":" + c.index
                else -> "x:$i"
            }
        }) { i ->
            val cell = items[i]
            Box(
                modifier = Modifier
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) { onPick(cell) }
                    .padding(3.dp),
                contentAlignment = Alignment.Center
            ) {
                when (cell) {
                    is EmojiCell.Unicode -> Text(
                        text = cell.emoji,
                        fontSize = 26.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.semantics { contentDescription = cell.emoji }
                    )
                    is EmojiCell.Custom -> StickerVisual(
                        context = context,
                        sticker = cell.sticker,
                        modifier = Modifier.fillMaxSize(),
                        glyphSize = 24
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomEmojiPackPage(
    context: Context,
    pack: StickerStore.Pack,
    onAtTop: (Boolean) -> Unit,
    onPick: (Int, StickerStore.Sticker) -> Unit
) {
    val gridState = rememberLazyGridState()
    rememberAtTopReporter(gridState, onAtTop)
    LazyVerticalGrid(
        columns = GridCells.Fixed(6),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            PackInfoRow(pack = pack)
        }
        items(pack.items.size, key = { i -> "p:${pack.name}:$i" }) { i ->
            val st = pack.items.getOrNull(i) ?: return@items
            Box(
                modifier = Modifier
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Button) { onPick(i, st) }
                    .padding(4.dp),
                contentAlignment = Alignment.Center
            ) {
                StickerVisual(
                    context = context,
                    sticker = st,
                    modifier = Modifier.fillMaxSize(),
                    glyphSize = 26
                )
            }
        }
    }
}

// ---------------------------------------------------------------- Stickers tab

private data class PackHeader(val pack: StickerStore.Pack)
private data class StickerCellData(val pack: StickerStore.Pack, val index: Int, val sticker: StickerStore.Sticker)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickersTab(
    context: Context,
    userId: String?,
    scope: kotlinx.coroutines.CoroutineScope,
    onStickerSelected: (StickerItem) -> Unit,
    onSharePack: (String) -> Unit,
    onAddPack: (String) -> Unit,
    onRemovePack: (String) -> Unit,
    onAtTop: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = colorResource(R.color.hg_surface)
    val textSecondary = colorResource(R.color.hg_text_2)
    val accentText = colorResource(R.color.hg_primary_text)
    val primaryContainer = colorResource(R.color.hg_primary_container)

    val packs = remember(StickerStore.packsVersion) { StickerStore.packs(context) }
    val regular = remember(packs) { dedupePackSections(packs.filter { !StickerStore.isEmojiPack(it) }) }

    var recentIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var favoriteIds by remember { mutableStateOf<List<String>>(emptyList()) }
    val recentVersion = ComposePickerBridge.recentVersion
    LaunchedEffect(userId, recentVersion) {
        if (!userId.isNullOrBlank()) {
            recentIds = withContext(Dispatchers.IO) { StickerStore.fetchRecentPackIds(userId) }
            favoriteIds = withContext(Dispatchers.IO) { StickerStore.fetchFavoritePackIds(userId) }
        }
    }
    val recentPacks = remember(recentIds, regular) {
        recentIds.mapNotNull { id -> regular.find { it.id == id } }
    }
    val favoritePacks = remember(favoriteIds, regular) {
        favoriteIds.mapNotNull { id -> regular.find { it.id == id } }
    }

    val sections = remember(regular) {
        val s = mutableListOf(STICKER_RECENT, STICKER_FAVORITES)
        regular.forEach { s.add("pack:" + it.name) }
        s.add(STICKER_CATALOG)
        s
    }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { sections.size })
    val chips = remember(sections) {
        sections.map {
            when {
                it == STICKER_RECENT -> context.getString(R.string.picker_recent)
                it == STICKER_FAVORITES -> context.getString(R.string.picker_favorites)
                it == STICKER_CATALOG -> context.getString(R.string.picker_catalog)
                it.startsWith("pack:") -> it.removePrefix("pack:")
                else -> it
            }
        }
    }

    Column(modifier = modifier.background(bg)) {
        ChipRow(
            chips = chips,
            selectedIndex = pagerState.currentPage,
            onSelect = { idx -> scope.launch { pagerState.animateScrollToPage(idx) } },
            selectedColor = primaryContainer,
            selectedText = accentText,
            normalText = textSecondary
        )
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth().weight(1f)
        ) { page ->
            val section = sections.getOrElse(page) { STICKER_RECENT }
            when {
                section == STICKER_RECENT -> MultiPackPage(
                    context = context,
                    packs = recentPacks,
                    emptyText = context.getString(R.string.picker_empty_state),
                    onStickerSelected = onStickerSelected,
                    onSharePack = onSharePack,
                    onRemovePack = onRemovePack,
                    onAtTop = onAtTop
                )
                section == STICKER_FAVORITES -> MultiPackPage(
                    context = context,
                    packs = favoritePacks,
                    emptyText = context.getString(R.string.picker_empty_state),
                    onStickerSelected = onStickerSelected,
                    onSharePack = onSharePack,
                    onRemovePack = onRemovePack,
                    onAtTop = onAtTop
                )
                section == STICKER_CATALOG -> CatalogPage(
                    context = context,
                    installedIds = remember(regular, packs) {
                        (regular + packs).mapNotNull { it.id }.toSet()
                    },
                    onAddPack = onAddPack,
                    onAtTop = onAtTop
                )
                else -> {
                    val name = section.removePrefix("pack:")
                    val pack = regular.find { it.name == name }
                    if (pack == null) {
                        EmptyState(textSecondary, onAtTop = onAtTop)
                    } else {
                        val isFav = pack.id != null && favoriteIds.contains(pack.id)
                        val showFav = !pack.id.isNullOrBlank() && !userId.isNullOrBlank()
                        SinglePackPage(
                            context = context,
                            pack = pack,
                            isFavorite = isFav,
                            showFavorite = showFav,
                            onToggleFavorite = {
                                val pid = pack.id
                                val uid = userId
                                if (!pid.isNullOrBlank() && !uid.isNullOrBlank()) {
                                    scope.launch {
                                        val nowFav = withContext(Dispatchers.IO) {
                                            StickerStore.toggleFavoritePack(uid, pid)
                                        }
                                        favoriteIds = if (nowFav) {
                                            listOf(pid) + favoriteIds.filter { it != pid }
                                        } else {
                                            favoriteIds.filter { it != pid }
                                        }
                                    }
                                }
                            },
                            onStickerSelected = onStickerSelected,
                            onSharePack = onSharePack,
                            onRemovePack = onRemovePack,
                            onAtTop = onAtTop
                        )
                    }
                }
            }
        }
    }
}

/** Hide duplicate section names: keep one chip per pack name, preferring an
 *  installed pack over the built-in one so it can be deleted. */
private fun dedupePackSections(packs: List<StickerStore.Pack>): List<StickerStore.Pack> {
    val byName = LinkedHashMap<String, StickerStore.Pack>()
    for (p in packs) {
        val key = (p.name ?: "").trim().lowercase()
        val prev = byName[key]
        if (prev == null || (prev.builtIn && !p.builtIn)) byName[key] = p
    }
    return byName.values.toList()
}

@Composable
private fun SinglePackPage(
    context: Context,
    pack: StickerStore.Pack,
    isFavorite: Boolean,
    showFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    onStickerSelected: (StickerItem) -> Unit,
    onSharePack: (String) -> Unit,
    onRemovePack: (String) -> Unit,
    onAtTop: (Boolean) -> Unit
) {
    val gridState = rememberLazyGridState()
    rememberAtTopReporter(gridState, onAtTop)
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            PackHeaderRow(
                pack = pack,
                isFavorite = isFavorite,
                showFavorite = showFavorite,
                canDelete = !pack.builtIn,
                onToggleFavorite = onToggleFavorite,
                onShare = { onSharePack(pack.name) },
                onDelete = { onRemovePack(pack.name) }
            )
        }
        items(pack.items.size) { i ->
            val st = pack.items.getOrNull(i) ?: return@items
            StickerCell(
                context = context,
                sticker = st,
                onClick = {
                    PickerRecent.recordSticker(context, pack.name, i)
                    onStickerSelected(StickerItem(pack.name, i))
                }
            )
        }
    }
}

@Composable
private fun MultiPackPage(
    context: Context,
    packs: List<StickerStore.Pack>,
    emptyText: String,
    onStickerSelected: (StickerItem) -> Unit,
    onSharePack: (String) -> Unit,
    onRemovePack: (String) -> Unit,
    onAtTop: (Boolean) -> Unit
) {
    if (packs.isEmpty()) {
        EmptyState(colorResource(R.color.hg_text_2), emptyText, onAtTop)
        return
    }
    val gridState = rememberLazyGridState()
    rememberAtTopReporter(gridState, onAtTop)
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        packs.forEach { pack ->
            item(span = { GridItemSpan(maxLineSpan) }) {
                PackHeaderRow(
                    pack = pack,
                    isFavorite = false,
                    showFavorite = false,
                    canDelete = !pack.builtIn,
                    onToggleFavorite = {},
                    onShare = { onSharePack(pack.name) },
                    onDelete = { onRemovePack(pack.name) }
                )
            }
            items(pack.items.size) { i ->
                val st = pack.items.getOrNull(i) ?: return@items
                StickerCell(
                    context = context,
                    sticker = st,
                    onClick = {
                        PickerRecent.recordSticker(context, pack.name, i)
                        onStickerSelected(StickerItem(pack.name, i))
                    }
                )
            }
        }
    }
}

@Composable
private fun PackHeaderRow(
    pack: StickerStore.Pack,
    isFavorite: Boolean,
    showFavorite: Boolean,
    canDelete: Boolean,
    onToggleFavorite: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val textColor = colorResource(R.color.hg_text)
    val textSecondary = colorResource(R.color.hg_text_2)
    val accentText = colorResource(R.color.hg_primary_text)
    val surface2 = colorResource(R.color.hg_surface_2)
    Column(modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = pack.name,
                color = textColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (showFavorite) {
                Text(
                    text = if (isFavorite) "★" else "☆",
                    color = if (isFavorite) accentText else textSecondary,
                    fontSize = 18.sp,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { onToggleFavorite() }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .semantics { contentDescription = "favorite" }
                )
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(surface2)
                    .clickable(role = Role.Button) { onShare() }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
                    .semantics { contentDescription = "share" },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = "↗", color = accentText, fontSize = 13.sp)
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.sticker_pack_share),
                    color = accentText,
                    fontSize = 11.sp,
                    maxLines = 1
                )
            }
            if (canDelete) {
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { onDelete() }
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .semantics { contentDescription = "delete" },
                    contentAlignment = Alignment.Center
                ) {
                    Text(text = "✕", color = textSecondary, fontSize = 14.sp)
                }
            }
        }
        val installsText = if (pack.installs > 0) {
            stringResource(R.string.sticker_pack_installs, pack.installs)
        } else {
            ""
        }
        val subtitle = listOfNotNull(
            pack.author.takeIf { it.isNotBlank() },
            installsText.takeIf { it.isNotBlank() }
        ).joinToString(" · ")
        if (subtitle.isNotBlank()) {
            Text(
                text = subtitle,
                color = textSecondary,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun PackInfoRow(pack: StickerStore.Pack) {
    val textColor = colorResource(R.color.hg_text)
    val textSecondary = colorResource(R.color.hg_text_2)
    Column(modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp)) {
        Text(
            text = pack.name,
            color = textColor,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (!pack.description.isNullOrBlank()) {
            Text(
                text = pack.description,
                color = textSecondary,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun StickerCell(
    context: Context,
    sticker: StickerStore.Sticker,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(5.dp)
            .semantics { contentDescription = sticker.name ?: "sticker" },
        contentAlignment = Alignment.Center
    ) {
        StickerVisual(
            context = context,
            sticker = sticker,
            modifier = Modifier.fillMaxSize(),
            glyphSize = 34
        )
    }
}

@Composable
private fun EmptyState(
    color: Color,
    text: String = stringResource(R.string.picker_empty_state),
    onAtTop: ((Boolean) -> Unit)? = null
) {
    // No scrollable grid: a swipe down from here may close the sheet.
    LaunchedEffect(Unit) { onAtTop?.invoke(true) }
    Box(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(text = text, color = color, fontSize = 14.sp, textAlign = TextAlign.Center)
    }
}

// ---------------------------------------------------------------- Catalog

@Composable
private fun CatalogPage(
    context: Context,
    installedIds: Set<String>,
    onAddPack: (String) -> Unit,
    onAtTop: (Boolean) -> Unit
) {
    val textColor = colorResource(R.color.hg_text)
    val textSecondary = colorResource(R.color.hg_text_2)
    val surface = colorResource(R.color.hg_surface_2)
    val accent = colorResource(R.color.hg_primary)
    var catalog by remember { mutableStateOf<List<Array<String>>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(retry) {
        loading = true
        catalog = withContext(Dispatchers.IO) {
            try { StickerStore.fetchPackCatalog() } catch (t: Throwable) { emptyList() }
        }
        loading = false
    }
    if (loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = accent, strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
        }
        return
    }
    if (catalog.isEmpty()) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.picker_empty_state),
                color = textSecondary,
                fontSize = 14.sp
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.picker_recent),
                color = accent,
                fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable { retry++ }.padding(8.dp)
            )
        }
        return
    }
    val gridState = rememberLazyGridState()
    rememberAtTopReporter(gridState, onAtTop)
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        state = gridState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(catalog.size) { i ->
            val row = catalog[i]
            val id = row.getOrElse(0) { "" }
            val name = row.getOrElse(1) { "" }
            val desc = row.getOrElse(2) { "" }
            val installs = row.getOrElse(3) { "0" }
            val installed = installedIds.contains(id)
            Column(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .background(surface)
                    .padding(12.dp)
            ) {
                Text(
                    text = name.ifBlank { stringResource(R.string.sticker_pack_untitled) },
                    color = textColor,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (desc.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = desc,
                        color = textSecondary,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.sticker_pack_installs, installs.toIntOrNull() ?: 0),
                    color = textSecondary,
                    fontSize = 10.sp,
                    maxLines = 1
                )
                Spacer(Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(34.dp)
                        .clip(RoundedCornerShape(17.dp))
                        .background(if (installed) colorResource(R.color.hg_surface_3) else accent)
                        .clickable(enabled = !installed && id.isNotEmpty(), role = Role.Button) {
                            onAddPack(id)
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(
                            if (installed) R.string.sticker_pack_installed_short else R.string.sticker_pack_install
                        ),
                        color = if (installed) textSecondary else colorResource(R.color.hg_on_primary),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Search

@Composable
private fun SearchResults(
    context: Context,
    query: String,
    emojiMode: Boolean,
    userId: String?,
    onEmojiSelected: (String) -> Unit,
    onStickerSelected: (StickerItem) -> Unit,
    onAtTop: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val textSecondary = colorResource(R.color.hg_text_2)
    val q = query.trim().lowercase()
    if (emojiMode) {
        val packs = remember(StickerStore.packsVersion) { StickerStore.packs(context) }
        val emojiPacks = remember(packs) { packs.filter { StickerStore.isEmojiPack(it) && !it.builtIn } }
        val cells = remember(q, emojiPacks) {
            val out = ArrayList<EmojiCell>()
            if (q.containsEmoji()) {
                // Direct emoji input: offer the typed emoji itself first.
                out.add(EmojiCell.Unicode(query.trim()))
            }
            for (e in emojiByKeyword(q)) {
                val c = EmojiCell.Unicode(e)
                if (!out.contains(c)) out.add(c)
            }
            for (p in emojiPacks) {
                p.items.forEachIndexed { idx, st ->
                    if (st != null && matchesStickerSearch(st, q, p.name)) {
                        out.add(EmojiCell.Custom(p, idx, st))
                    }
                }
            }
            out
        }
        if (cells.isEmpty()) {
            EmptyState(textSecondary, stringResource(R.string.picker_nothing_found), onAtTop)
        } else {
            EmojiGrid(
                items = cells,
                onAtTop = onAtTop,
                onPick = { cell ->
                    when (cell) {
                        is EmojiCell.Unicode -> {
                            PickerRecent.recordEmoji(context, cell.emoji)
                            onEmojiSelected(cell.emoji)
                        }
                        is EmojiCell.Custom -> {
                            PickerRecent.recordCustomEmoji(context, cell.pack.name, cell.index)
                            onEmojiSelected(StickerStore.emojiToken(cell.pack, cell.index, cell.sticker))
                        }
                    }
                }
            )
        }
        return
    }
    val packs = remember(StickerStore.packsVersion) { StickerStore.packs(context) }
    val regular = remember(packs) { packs.filter { !StickerStore.isEmojiPack(it) } }
    val results = remember(q, regular) {
        val out = ArrayList<StickerCellData>()
        for (p in regular) {
            p.items.forEachIndexed { idx, st ->
                if (out.size < 240 && st != null && !StickerStore.isEmojiGlyphSticker(st)
                    && matchesStickerSearch(st, q, p.name)) {
                    out.add(StickerCellData(p, idx, st))
                }
            }
        }
        out
    }
    if (results.isEmpty()) {
        EmptyState(textSecondary, stringResource(R.string.picker_nothing_found), onAtTop)
        return
    }
    val gridState = rememberLazyGridState()
    rememberAtTopReporter(gridState, onAtTop)
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        state = gridState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        items(results.size) { i ->
            val r = results[i]
            StickerCell(
                context = context,
                sticker = r.sticker,
                onClick = {
                    PickerRecent.recordSticker(context, r.pack.name, r.index)
                    onStickerSelected(StickerItem(r.pack.name, r.index))
                }
            )
        }
    }
}

private fun matchesStickerSearch(st: StickerStore.Sticker, q: String, packName: String?): Boolean {
    if (st.keywords != null && st.keywords.lowercase().contains(q)) return true
    if (st.name != null && st.name.lowercase().contains(q)) return true
    if (st.value != null && st.value.lowercase().contains(q)) return true
    if (st.alt != null && st.alt.lowercase().contains(q)) return true
    if (packName != null && packName.lowercase().contains(q)) return true
    return false
}

private fun String.containsEmoji(): Boolean {
    var i = 0
    while (i < length) {
        val cp = codePointAt(i)
        if ((cp in 0x1F000..0x1FAFF) || (cp in 0x2600..0x27BF) || cp == 0x2764) return true
        i += Character.charCount(cp)
    }
    return false
}

// ---------------------------------------------------------------- Visuals

@Composable
private fun StickerVisual(
    context: Context,
    sticker: StickerStore.Sticker,
    modifier: Modifier = Modifier,
    glyphSize: Int = 32
) {
    val url = sticker.url
    when {
        StickerStore.isEmojiGlyphSticker(sticker) -> {
            Text(
                text = sticker.value ?: "",
                fontSize = glyphSize.sp,
                textAlign = TextAlign.Center,
                modifier = modifier
            )
        }
        url.isNullOrEmpty() && !sticker.value.isNullOrEmpty() -> {
            val resId = remember(sticker.value) {
                context.resources.getIdentifier(sticker.value, "drawable", context.packageName)
            }
            if (resId != 0) {
                Image(
                    painter = painterResource(resId),
                    contentDescription = sticker.name,
                    contentScale = ContentScale.Fit,
                    modifier = modifier
                )
            } else {
                Text(
                    text = "🖼",
                    fontSize = (glyphSize - 8).coerceAtLeast(16).sp,
                    color = colorResource(R.color.hg_text_2),
                    modifier = modifier
                )
            }
        }
        !url.isNullOrEmpty() && sticker.type == "video" -> {
            VideoThumb(context, sticker, modifier)
        }
        !url.isNullOrEmpty() && url.endsWith(".tgs") -> {
            TgsVisual(url, modifier)
        }
        !url.isNullOrEmpty() -> {
            RemoteVisual(context, sticker, modifier)
        }
        else -> {
            Text(
                text = "🖼",
                fontSize = (glyphSize - 8).coerceAtLeast(16).sp,
                color = colorResource(R.color.hg_text_2),
                modifier = modifier
            )
        }
    }
}

@Composable
private fun RemoteVisual(
    context: Context,
    sticker: StickerStore.Sticker,
    modifier: Modifier = Modifier
) {
    var file by remember(sticker.url, sticker.key) { mutableStateOf<File?>(null) }
    var failed by remember(sticker.url, sticker.key) { mutableStateOf(false) }
    LaunchedEffect(sticker.url, sticker.key) {
        file = withContext(Dispatchers.IO) {
            try {
                StickerStore.cacheStickerFile(context, sticker.url, sticker.key, sticker.name)
            } catch (t: Throwable) {
                null
            }
        }
        if (file == null) failed = true
    }
    val f = file
    when {
        f != null -> {
            AsyncImage(
                model = f,
                contentDescription = sticker.name,
                contentScale = ContentScale.Fit,
                modifier = modifier
            )
        }
        failed -> {
            Text(
                text = "🖼",
                fontSize = 22.sp,
                color = colorResource(R.color.hg_text_2),
                modifier = modifier
            )
        }
        else -> {
            Box(modifier = modifier, contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    color = colorResource(R.color.hg_text_3),
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

@Composable
private fun VideoThumb(
    context: Context,
    sticker: StickerStore.Sticker,
    modifier: Modifier = Modifier
) {
    var frame by remember(sticker.url, sticker.key) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(sticker.url, sticker.key) { mutableStateOf(false) }
    LaunchedEffect(sticker.url, sticker.key) {
        val bmp = withContext(Dispatchers.IO) {
            var retriever: MediaMetadataRetriever? = null
            try {
                val f = StickerStore.cacheStickerFile(context, sticker.url, sticker.key, sticker.name)
                    ?: return@withContext null
                retriever = MediaMetadataRetriever()
                retriever.setDataSource(f.absolutePath)
                retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (t: Throwable) {
                null
            } finally {
                try { retriever?.release() } catch (t: Throwable) { }
            }
        }
        frame = bmp
        if (bmp == null) failed = true
    }
    val b = frame
    if (b != null) {
        Image(
            bitmap = b.asImageBitmap(),
            contentDescription = sticker.name,
            contentScale = ContentScale.Fit,
            modifier = modifier
        )
    } else if (failed) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            Text(text = "▶", fontSize = 22.sp, color = colorResource(R.color.hg_text_2))
        }
    } else {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                color = colorResource(R.color.hg_text_3),
                strokeWidth = 2.dp,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun TgsVisual(url: String, modifier: Modifier = Modifier) {
    var json by remember(url) { mutableStateOf<String?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url) {
        try {
            val bytes = withContext(Dispatchers.IO) { java.net.URL(url).readBytes() }
            val decompressed = GZIPInputStream(ByteArrayInputStream(bytes)).readBytes()
            json = String(decompressed, Charsets.UTF_8)
        } catch (t: Throwable) {
            failed = true
        }
    }
    if (failed) {
        Text(text = "🎬", fontSize = 22.sp, color = colorResource(R.color.hg_text_2), modifier = modifier)
    } else if (json != null) {
        val composition by rememberLottieComposition(LottieCompositionSpec.JsonString(json!!))
        LottieAnimation(composition = composition, modifier = modifier)
    } else {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                color = colorResource(R.color.hg_text_3),
                strokeWidth = 2.dp,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

// ---------------------------------------------------------------- data

data class StickerItem(
    val packName: String,
    val index: Int
)

private const val EMOJI_RECENT = "\u0001recent"
private const val EMOJI_ALL = "\u0001all"
private const val STICKER_RECENT = "\u0001recent"
private const val STICKER_FAVORITES = "\u0001fav"
private const val STICKER_CATALOG = "\u0001catalog"

private val DEFAULT_FREQUENT_EMOJI = listOf(
    "😂", "😍", "🥰", "😎", "🤔", "👍", "🙏", "👏", "🔥", "❤️",
    "🎉", "💯", "😀", "😘", "🥳", "😢", "💪", "👋", "✨", "⭐",
    "🫶", "🤩", "😴", "🤗"
)

private val PICKER_EMOJIS = listOf(
    "😀", "😂", "😍", "🥰", "😘", "😎", "🤩", "🥳", "😇", "🤪",
    "😜", "😴", "🤔", "🫠", "🫡", "🤯", "🥺", "😢", "😡", "😱",
    "🙄", "😬", "🤗", "🙏", "👏", "👍", "👌", "🤝", "💯", "🔥",
    "❤️", "💔", "💕", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
    "🎉", "🎂", "🍺", "☕", "🌹", "⚡", "⭐", "💪", "👋", "✌️",
    "🤞", "🫶", "👀", "💤", "😹", "😻", "🐶", "🐱", "🦄", "🐸",
    "🌸", "🍀", "🌈", "☀️", "🌙", "🍕", "🍫", "🎁", "🎈", "💎",
    "🚀", "🏆", "💰", "📱", "🎧", "🎮", "⚽", "🏀", "🚗", "🏖️",
    "😅", "😆", "😉", "😊", "🙂", "😋", "😛", "🤤", "😌", "😷",
    "🤒", "🤕", "🤑", "🤠", "🥸", "😈", "👻", "👽", "🤖", "💩",
    "🙌", "👊", "💥", "✨", "❄️", "🌊", "🍓", "🍇", "🌺", "🦋"
)

private fun emojiByKeyword(query: String): List<String> {
    val q = query.lowercase()
    val map = mapOf(
        "smile" to listOf("😀", "😃", "😄", "😁", "😆"),
        "улыб" to listOf("😀", "🙂", "😊", "😄", "😁"),
        "heart" to listOf("❤️", "🧡", "💛", "💚", "💙"),
        "серд" to listOf("❤️", "💕", "💖", "💔", "😍"),
        "fire" to listOf("🔥", "✨", "💫", "⭐", "🌟"),
        "огон" to listOf("🔥", "✨", "💫", "⭐", "🌟"),
        "laugh" to listOf("😂", "🤣", "😆", "😅", "😄"),
        "смех" to listOf("😂", "🤣", "😆", "😅", "😄"),
        "cry" to listOf("😭", "😢", "😥", "😰", "😱"),
        "плак" to listOf("😭", "😢", "😥", "😰", "😱"),
        "thumbs" to listOf("👍", "👎", "👏", "🙌", "🤝"),
        "палец" to listOf("👍", "👎", "👏", "🙌", "🤝"),
        "party" to listOf("🎉", "🎊", "🥳", "🎈", "🎁"),
        "празд" to listOf("🎉", "🎊", "🥳", "🎈", "🎁"),
        "food" to listOf("🍎", "🍕", "🍔", "🍟", "🌭"),
        "ед" to listOf("🍎", "🍕", "🍔", "🍟", "🌭"),
        "animal" to listOf("🐶", "🐱", "🐭", "🐹", "🐰"),
        "живот" to listOf("🐶", "🐱", "🐭", "🐹", "🐰"),
        "travel" to listOf("✈️", "🚗", "🚀", "🚂", "🚢"),
        "путеш" to listOf("✈️", "🚗", "🚀", "🚂", "🚢"),
        "cat" to listOf("🐱", "😻", "😹"),
        "кот" to listOf("🐱", "😻", "😹"),
        "кош" to listOf("🐱", "😻", "😹"),
        "dog" to listOf("🐶"),
        "собак" to listOf("🐶"),
        "пёс" to listOf("🐶"),
        "cool" to listOf("😎", "🔥"),
        "крут" to listOf("😎", "🔥"),
        "kiss" to listOf("😘", "😗", "😚"),
        "поцел" to listOf("😘", "😗", "😚"),
        "love" to listOf("😍", "❤️", "😘"),
        "люб" to listOf("😍", "❤️", "😘"),
        "angry" to listOf("😡", "🤬", "😠"),
        "зл" to listOf("😡", "🤬", "😠"),
        "sad" to listOf("😢", "😞", "🥺"),
        "груст" to listOf("😢", "😞", "🥺"),
        "thanks" to listOf("🙏", "🤝"),
        "спас" to listOf("🙏", "🤝"),
        "sleep" to listOf("😴", "💤"),
        "спат" to listOf("😴", "💤"),
        "rocket" to listOf("🚀", "🔥"),
        "ракет" to listOf("🚀", "🔥"),
        "money" to listOf("💰", "🤑", "💎"),
        "деньг" to listOf("💰", "🤑", "💎"),
        "coffee" to listOf("☕"),
        "кофе" to listOf("☕"),
        "flower" to listOf("🌸", "🌹", "🌺"),
        "цвет" to listOf("🌸", "🌹", "🌺"),
        "sun" to listOf("☀️", "🌈"),
        "солн" to listOf("☀️", "🌈")
    )
    for ((key, emojis) in map) {
        if (key.contains(q) || q.contains(key)) return emojis
    }
    return emptyList()
}
