package com.haligali.messenger.ui.stickers

import androidx.compose.ui.platform.ComposeView

object ComposePickerBridge {
    fun setup(
        composeView: ComposeView,
        onEmojiSelected: (String) -> Unit,
        onStickerSelected: (StickerItem) -> Unit,
        onGifSelected: (String) -> Unit,
        onSearch: (String) -> Unit,
        onAddPack: (String) -> Unit = {}
    ) {
        composeView.setContent {
            StickerPanelCompose(
                onEmojiSelected = onEmojiSelected,
                onStickerSelected = onStickerSelected,
                onGifSelected = onGifSelected,
                onSearch = onSearch,
                onAddPack = onAddPack
            )
        }
    }
}
