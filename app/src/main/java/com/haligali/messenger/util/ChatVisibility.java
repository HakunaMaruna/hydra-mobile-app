package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;

import com.haligali.messenger.R;
import com.haligali.messenger.model.ChatType;

/** Public/private pill for channels and group chats. */
public final class ChatVisibility {
    private ChatVisibility() {}

    public static boolean isPublic(@NonNull Context ctx, @NonNull String peer) {
        return !ChannelSettings.inviteOnly(ctx, peer);
    }

    @NonNull public static String label(@NonNull Context ctx, @NonNull ChatType type, boolean isPublic) {
        if (type == ChatType.CHANNEL) {
            return ctx.getString(isPublic
                    ? R.string.chat_visibility_public_channel
                    : R.string.chat_visibility_private_channel);
        }
        if (type == ChatType.GROUP) {
            return ctx.getString(isPublic
                    ? R.string.chat_visibility_public_group
                    : R.string.chat_visibility_private_group);
        }
        return "";
    }

    public static void bind(@Nullable android.widget.TextView badge, @NonNull Context ctx, @NonNull String peer, @NonNull ChatType type) {
        if (badge == null) return;
        if (type != ChatType.CHANNEL && type != ChatType.GROUP) {
            badge.setVisibility(android.view.View.GONE);
            return;
        }
        boolean isPublic = isPublic(ctx, peer);
        badge.setText(label(ctx, type, isPublic));
        // Same neutral style for public and private: gray; only the text differs.
        badge.setTextColor(ctx.getResources().getColor(
                R.color.hg_chat_badge_public_text, null));
        badge.setBackgroundResource(R.drawable.bg_chat_badge_public);
        badge.setVisibility(android.view.View.VISIBLE);
    }
}
