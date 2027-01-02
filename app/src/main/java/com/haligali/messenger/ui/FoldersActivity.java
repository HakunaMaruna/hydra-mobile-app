package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.ChatFolder;
import com.haligali.messenger.util.FoldersStore;
import com.haligali.messenger.util.FoldersSync;

import java.util.List;

/**
 * Settings screen: manage chat folders (order, edit, delete). Reordering uses
 * explicit up/down arrows — deterministic on any screen size and reliable on
 * the emulator; the order here is exactly the tab order on the chats screen.
 */
public class FoldersActivity extends BaseActivity {
    private LinearLayout listView;
    private View emptyView;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FoldersStore.list(this); // triggers one-time legacy migration
        setContentView(R.layout.activity_folders);
        if (findViewById(R.id.back) != null) findViewById(R.id.back).setOnClickListener(v -> finish());
        listView = findViewById(R.id.foldersList);
        emptyView = findViewById(R.id.foldersEmpty);
        if (findViewById(R.id.addFolder) != null) {
            findViewById(R.id.addFolder).setOnClickListener(v ->
                    startActivity(new Intent(this, FolderEditActivity.class)));
        }
        if (emptyView != null) {
            ImageView icon = emptyView.findViewById(R.id.emptyStateIcon);
            TextView title = emptyView.findViewById(R.id.emptyStateTitle);
            TextView subtitle = emptyView.findViewById(R.id.emptyStateSubtitle);
            TextView action = emptyView.findViewById(R.id.emptyStateAction);
            if (icon != null) icon.setImageResource(R.drawable.ic_folder_move);
            if (title != null) title.setText(R.string.folders_empty);
            if (subtitle != null) {
                subtitle.setText(R.string.folders_synced_hint);
                subtitle.setVisibility(View.VISIBLE);
            }
            if (action != null) {
                action.setText(R.string.folders_add);
                action.setVisibility(View.VISIBLE);
            }
            emptyView.setOnClickListener(v -> startActivity(new Intent(this, FolderEditActivity.class)));
        }
        rerender();
    }

    @Override protected void onResume() {
        super.onResume();
        rerender();
        FoldersSync.syncAllAsync(this, this::rerender);
    }

    private void rerender() {
        if (listView == null) return;
        listView.removeAllViews();
        List<ChatFolder> folders = FoldersStore.list(this);
        if (emptyView != null) emptyView.setVisibility(folders.isEmpty() ? View.VISIBLE : View.GONE);
        for (int i = 0; i < folders.size(); i++) {
            listView.addView(buildRow(folders.get(i), i, folders.size()));
        }
    }

    private View buildRow(ChatFolder f, int index, int total) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundResource(R.drawable.bg_settings_card);
        row.setClickable(true);
        row.setFocusable(true);
        int pad = dp(12);
        row.setPadding(pad, pad, dp(8), pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(8);
        row.setLayoutParams(lp);

        // Colored avatar: folder icon or first letter.
        TextView avatar = new TextView(this);
        avatar.setGravity(Gravity.CENTER);
        avatar.setTextSize(18f);
        avatar.setText(f.icon.isEmpty() ? firstLetter(f.name) : f.icon);
        avatar.setTextColor(contrastColor(parseColor(f.color)));
        GradientDrawable avatarBg = new GradientDrawable();
        avatarBg.setCornerRadius(dp(12));
        avatarBg.setColor(parseColor(f.color));
        avatar.setBackground(avatarBg);
        row.addView(avatar, new LinearLayout.LayoutParams(dp(42), dp(42)));

        // Name + rule summary + unread count.
        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(12));
        text.setLayoutParams(tlp);
        TextView name = new TextView(this);
        name.setText(f.name);
        name.setTextColor(getResources().getColor(R.color.text_primary));
        name.setTextAppearance(R.style.TextAppearance_HG_Title);
        name.setSingleLine(true);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        text.addView(name);
        TextView summary = new TextView(this);
        summary.setText(summaryOf(f));
        summary.setTextColor(getResources().getColor(R.color.text_secondary));
        summary.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
        text.addView(summary);
        int unread = unreadFor(f);
        if (unread > 0) {
            TextView badge = new TextView(this);
            badge.setText(unread > 99 ? "99+" : String.valueOf(unread));
            badge.setTextColor(getResources().getColor(R.color.hg_on_primary));
            badge.setTextSize(11f);
            badge.setGravity(Gravity.CENTER);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(10));
            bg.setColor(getResources().getColor(R.color.hg_primary));
            badge.setBackground(bg);
            badge.setPadding(dp(6), dp(1), dp(6), dp(1));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(dp(6));
            text.addView(badge, blp);
        }
        row.addView(text);

        row.addView(arrowButton("↑", R.string.folder_move_up, index == 0, () -> move(f.id, -1)));
        row.addView(arrowButton("↓", R.string.folder_move_down, index == total - 1, () -> move(f.id, 1)));

        ImageButton delete = new ImageButton(this);
        delete.setImageResource(R.drawable.ic_trash);
        delete.setBackgroundResource(R.drawable.tab_ripple);
        delete.setColorFilter(getResources().getColor(R.color.text_secondary));
        delete.setContentDescription(getString(R.string.folder_delete));
        delete.setPadding(dp(10), dp(10), dp(10), dp(10));
        delete.setOnClickListener(v -> confirmDelete(f));
        row.addView(delete, new LinearLayout.LayoutParams(dp(40), dp(40)));

        row.setOnClickListener(v -> {
            Intent i = new Intent(this, FolderEditActivity.class);
            i.putExtra(FolderEditActivity.EXTRA_FOLDER_ID, f.id);
            startActivity(i);
        });
        return row;
    }

    private TextView arrowButton(String glyph, int descRes, boolean disabled, Runnable onClick) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextSize(18f);
        tv.setGravity(Gravity.CENTER);
        tv.setTextColor(getResources().getColor(disabled ? R.color.text_tertiary : R.color.text_secondary));
        tv.setAlpha(disabled ? 0.35f : 1f);
        tv.setContentDescription(getString(descRes));
        tv.setBackgroundResource(R.drawable.tab_ripple);
        tv.setOnClickListener(v -> { if (!disabled) onClick.run(); });
        tv.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(40)));
        return tv;
    }

    private void move(String id, int delta) {
        if (FoldersStore.move(this, id, delta)) {
            FoldersSync.pushAsync(this);
            rerender();
        }
    }

    private void confirmDelete(ChatFolder f) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.folder_delete)
                .setMessage(getString(R.string.folder_delete_confirm, f.name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.folder_delete, (d, w) -> {
                    FoldersStore.remove(this, f.id);
                    FoldersSync.pushAsync(this);
                    rerender();
                })
                .show();
    }

    private String summaryOf(ChatFolder f) {
        StringBuilder sb = new StringBuilder();
        if (f.unreadOnly) sb.append(getString(R.string.folder_rule_unread));
        if (!f.includeTypes.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            StringBuilder t = new StringBuilder();
            for (String key : f.includeTypes) {
                if (t.length() > 0) t.append(", ");
                t.append(typeLabel(key));
            }
            sb.append(getString(R.string.folder_rule_types, t.toString()));
        }
        if (f.includeArchived) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(getString(R.string.folder_archive));
        }
        if (sb.length() == 0) sb.append(getString(R.string.folder_rule_summary_manual));
        if (!f.includeChats.isEmpty()) {
            sb.append(" · ").append(getString(R.string.folder_selected_count, f.includeChats.size()));
        }
        return sb.toString();
    }

    private String typeLabel(String key) {
        if ("group".equals(key)) return getString(R.string.folder_type_group);
        if ("channel".equals(key)) return getString(R.string.folder_type_channel);
        if ("bot".equals(key)) return getString(R.string.folder_type_bot);
        return getString(R.string.folder_type_direct);
    }

    private int unreadFor(ChatFolder f) {
        int unread = 0;
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null) continue;
            if (ChatStore.isFavoritesPeer(c.peer)) continue;
            if (ChatStore.unreadCount(c.peer) <= 0) continue;
            boolean archived = com.haligali.messenger.util.ChatFolders.isArchived(this, c.peer);
            if (f.matches(c.peer, ChatFolder.typeKeyOf(c), true, archived)) unread++;
        }
        return unread;
    }

    private String firstLetter(String name) {
        String t = name == null ? "" : name.trim();
        return t.isEmpty() ? "?" : t.substring(0, 1).toUpperCase();
    }

    private int parseColor(String hex) {
        try { return Color.parseColor(hex); } catch (Throwable t) { return Color.parseColor(ChatFolder.DEFAULT_COLOR); }
    }

    private int contrastColor(int bg) {
        double lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255.0;
        return lum > 0.62 ? Color.parseColor("#111113") : Color.WHITE;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
