package com.haligali.messenger.ui.stickers

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StickerPanelCompose(
    onEmojiSelected: (String) -> Unit = {},
    onStickerSelected: (StickerItem) -> Unit = {},
    onGifSelected: (String) -> Unit = {},
    onSearch: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val pagerState = rememberPagerState(pageCount = { 3 })
    val scope = rememberCoroutineScope()
    var searchQuery by remember { mutableStateOf("") }

    Column(modifier = modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it; onSearch(it) },
            placeholder = { Text("Search emoji, stickers, GIFs", color = Color.Gray) },
            modifier = Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 8.dp, vertical = 4.dp),
            singleLine = true,
            shape = RoundedCornerShape(20.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Color(0xFF3A3A3C),
                unfocusedBorderColor = Color(0xFF3A3A3C),
                focusedContainerColor = Color(0xFF2C2C2E),
                unfocusedContainerColor = Color(0xFF2C2C2E)
            )
        )

        TabRow(
            selectedTabIndex = pagerState.currentPage,
            containerColor = Color(0xFF1C1C1E),
            contentColor = Color.White
        ) {
            listOf("Emoji", "GIF", "Stickers").forEachIndexed { index, title ->
                Tab(
                    selected = pagerState.currentPage == index,
                    onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                    text = { Text(title, fontSize = 14.sp) }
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
                2 -> StickersTab(onStickerSelected = onStickerSelected)
            }
        }
    }
}

@Composable
private fun EmojiTab(onEmojiSelected: (String) -> Unit) {
    val sections = listOf("Recent", "Favorites", "Smileys", "People", "Animals", "Food", "Travel", "Objects", "Symbols")
    SwipeableSections(sections = sections) { section ->
        when (section) {
            "Recent" -> EmojiGrid(emojiList = recentEmojis, onEmojiSelected = onEmojiSelected)
            "Favorites" -> EmojiGrid(emojiList = favoriteEmojis, onEmojiSelected = onEmojiSelected)
            else -> EmojiGrid(emojiList = emojiByCategory(section), onEmojiSelected = onEmojiSelected)
        }
    }
}

@Composable
private fun GifTab(onGifSelected: (String) -> Unit) {
    val sections = listOf("Trending", "Recent", "Favorites")
    SwipeableSections(sections = sections) { section ->
        GifGrid(section = section, onGifSelected = onGifSelected)
    }
}

@Composable
private fun StickersTab(onStickerSelected: (StickerItem) -> Unit) {
    val sections = listOf("Recent", "Favorites", "Installed", "Trending")
    SwipeableSections(sections = sections) { section ->
        StickerGrid(section = section, onStickerSelected = onStickerSelected)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SwipeableSections(
    sections: List<String>,
    content: @Composable (String) -> Unit
) {
    val pagerState = rememberPagerState(pageCount = { sections.size })
    val scope = rememberCoroutineScope()

    Column {
        ScrollableTabRow(
            selectedTabIndex = pagerState.currentPage,
            containerColor = Color(0xFF1C1C1E),
            contentColor = Color.White,
            edgePadding = 8.dp
        ) {
            sections.forEachIndexed { index, title ->
                Tab(
                    selected = pagerState.currentPage == index,
                    onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
                    text = { Text(title, fontSize = 12.sp) }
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
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(4.dp)
    ) {
        items(emojiList) { emoji ->
            Text(
                text = emoji,
                fontSize = 24.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .aspectRatio(1f)
                    .clickable { onEmojiSelected(emoji) }
                    .padding(2.dp)
            )
        }
    }
}

@Composable
private fun GifGrid(section: String, onGifSelected: (String) -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("GIF $section", color = Color.Gray)
    }
}

@Composable
private fun StickerGrid(section: String, onStickerSelected: (StickerItem) -> Unit) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text("Stickers $section", color = Color.Gray)
    }
}

data class StickerItem(
    val id: String,
    val name: String,
    val url: String?,
    val packId: String?,
    val isAnimated: Boolean = false
)

private val recentEmojis = listOf("😀", "😂", "❤️", "👍", "🔥", "😍", "🎉", "🤔", "😎", "😭")
private val favoriteEmojis = listOf("❤️", "🔥", "👍", "😍")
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
