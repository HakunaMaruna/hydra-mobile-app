package com.haligali.messenger.ui.stickers

import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView

/**
 * Bridge between the Java chat activity and the Compose sticker/emoji panel.
 *
 * <p>[contentAtTop] is updated by the panel whenever the visible grid is at
 * its top edge. The activity reads it in dispatchTouchEvent so a downward
 * swipe over the grid closes the panel only when the list cannot scroll up
 * any further (same rule as Telegram's bottom sheet).</p>
 */
object ComposePickerBridge {
    /** Bumped after a sticker is sent so the visible panel reloads "Recent". */
    var recentVersion by mutableStateOf(0)
        private set

    fun bumpRecent() {
        recentVersion++
    }

    private var openCounter: Int = 0

    @Volatile
    private var contentAtTop: Boolean = true

    fun setContentAtTop(value: Boolean) {
        contentAtTop = value
    }

    @JvmStatic
    fun isContentAtTop(): Boolean = contentAtTop

    fun setup(
        composeView: ComposeView,
        userId: String?,
        onEmojiSelected: (String) -> Unit,
        onStickerSelected: (StickerItem) -> Unit,
        onCreatePack: () -> Unit,
        onSharePack: (String) -> Unit,
        onAddPack: (String) -> Unit,
        onRemovePack: (String) -> Unit = {}
    ) {
        contentAtTop = true
        // Fresh state on every bind: each open starts on the Emoji tab with
        // an empty search instead of the previous search/tab.
        val token = ++openCounter
        composeView.setContent {
            key(token) {
                StickerPanelCompose(
                    userId = userId,
                    onEmojiSelected = onEmojiSelected,
                    onStickerSelected = onStickerSelected,
                    onCreatePack = onCreatePack,
                    onSharePack = onSharePack,
                    onAddPack = onAddPack,
                    onRemovePack = onRemovePack
                )
            }
        }
    }
}
