package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.ChatFolder;
import com.haligali.messenger.util.FoldersStore;
import com.haligali.messenger.util.FoldersSync;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings screen: manage chat folders (order, edit, delete). Reordering works
 * via long-press drag (Telegram-style) and keeps explicit up/down arrows as a
 * deterministic fallback; the order here is exactly the tab order on the chats
 * screen.
 */
public class FoldersActivity extends BaseActivity {
    /** Distance from the list edges (dp) where a drag starts auto-scrolling. */
    private static final int DRAG_SCROLL_EDGE_DP = 80;
    /** Max auto-scroll step per MOVE event (dp). */
    private static final int DRAG_SCROLL_STEP_DP = 16;

    private LinearLayout listView;
    private ScrollView foldersScroll;
    private View emptyView;

    /** Snapshot of the rows currently rendered, in display order (used while dragging). */
    private List<ChatFolder> rows = new ArrayList<>();
    private boolean dragging;
    private View dragRow;
    private int dragFrom = -1;
    private int dragTarget = -1;
    private float touchDownRawY;
    /** Reused buffer for the scroll view's screen position (no per-MOVE allocation). */
    private final int[] scrollLoc = new int[2];

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FoldersStore.list(this); // triggers one-time legacy migration
        setContentView(R.layout.activity_folders);
        if (findViewById(R.id.back) != null) findViewById(R.id.back).setOnClickListener(v -> finish());
        listView = findViewById(R.id.foldersList);
        foldersScroll = findViewById(R.id.foldersScroll);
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
        FoldersSync.syncAllAsync(this, () -> {
            rerender();
            if (FoldersStore.consumeConflict(this)) {
                android.widget.Toast.makeText(this, R.string.folder_sync_conflict,
                        android.widget.Toast.LENGTH_LONG).show();
            }
        });
    }

    private void rerender() {
        // A drag in progress owns the row views; it rerenders itself when it ends.
        if (listView == null || dragging) return;
        listView.removeAllViews();
        List<ChatFolder> folders = FoldersStore.list(this);
        rows = new ArrayList<>(folders);
        if (emptyView != null) emptyView.setVisibility(folders.isEmpty() ? View.VISIBLE : View.GONE);
        UnreadFacts facts = loadUnreadFacts();
        for (int i = 0; i < folders.size(); i++) {
            listView.addView(buildRow(folders.get(i), i, folders.size(), facts));
        }
    }

    /** One-pass snapshot of chats and archive flags for folder unread counters. */
    private static final class UnreadFacts {
        final List<Conversation> convs = new ArrayList<>();
        final java.util.Map<String, Boolean> archived = new java.util.HashMap<>();
    }

    private UnreadFacts loadUnreadFacts() {
        UnreadFacts f = new UnreadFacts();
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null) continue;
            if (c.type == com.haligali.messenger.model.ChatType.FAVORITES) continue;
            if (ChatStore.isFavoritesPeer(c.peer)) continue;
            if ("events".equals(com.haligali.messenger.util.Usernames.localpart(c.peer))) continue;
            if (ChatStore.unreadCount(c.peer) <= 0) continue;
            f.convs.add(c);
            // Parse archived_json once per chat, not once per (folder x chat).
            f.archived.put(c.peer, com.haligali.messenger.util.ChatFolders.isArchived(this, c.peer));
        }
        return f;
    }

    /** Long-press starts a drag on this row; the finger Y is tracked from touch-down. */
    private boolean onRowTouch(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchDownRawY = e.getRawY();
                return false;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) return false;
                onDragMove(e.getRawY());
                return true;
            case MotionEvent.ACTION_UP:
                if (!dragging) return false;
                endDrag(true);
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (!dragging) return false;
                endDrag(false);
                return true;
            default:
                return false;
        }
    }

    private void beginDrag(View row, int index) {
        if (index < 0 || index >= rows.size()) return;
        dragging = true;
        dragRow = row;
        dragFrom = index;
        dragTarget = index;
        row.setElevation(dp(8));
        row.setAlpha(0.96f);
        row.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        // Keep the ScrollView from stealing the gesture while the row is dragged.
        if (listView.getParent() != null) listView.getParent().requestDisallowInterceptTouchEvent(true);
    }

    private void onDragMove(float rawY) {
        if (dragRow == null) return;
        autoScroll(rawY);
        float delta = rawY - touchDownRawY;
        dragRow.setTranslationY(delta);
        int dragCenter = dragRow.getTop() + dragRow.getHeight() / 2 + Math.round(delta);
        int target = dragFrom;
        for (int i = 0; i < listView.getChildCount(); i++) {
            if (i == dragFrom) continue;
            View child = listView.getChildAt(i);
            int center = child.getTop() + child.getHeight() / 2;
            if (i > dragFrom && dragCenter > center) target = Math.max(target, i);
            else if (i < dragFrom && dragCenter < center) target = Math.min(target, i);
        }
        if (target != dragTarget) {
            dragTarget = target;
            applyGapShifts();
        }
    }

    /**
     * Scrolls the list while the finger sits near its top/bottom edge so long
     * folder lists can be reordered in one gesture. The step grows towards the
     * edge; the touch-down anchor is shifted by the real scroll amount so the
     * dragged row keeps following the finger and the target row stays correct.
     */
    private void autoScroll(float rawY) {
        if (foldersScroll == null) return;
        foldersScroll.getLocationOnScreen(scrollLoc);
        int top = scrollLoc[1];
        int bottom = top + foldersScroll.getHeight();
        int edge = dp(DRAG_SCROLL_EDGE_DP);
        int dir;
        float depth;
        if (rawY < top + edge) {
            dir = -1;
            depth = (top + edge - rawY) / edge;
        } else if (rawY > bottom - edge) {
            dir = 1;
            depth = (rawY - (bottom - edge)) / edge;
        } else {
            return;
        }
        if (!foldersScroll.canScrollVertically(dir)) return;
        int step = Math.max(1, Math.round(dp(DRAG_SCROLL_STEP_DP) * Math.min(1f, depth)));
        int before = foldersScroll.getScrollY();
        foldersScroll.scrollBy(0, dir * step);
        // Content moved up by scrollDy -> the row must move down by the same amount.
        touchDownRawY -= foldersScroll.getScrollY() - before;
    }

    /** Slides the crossed rows aside so the drop slot is visible under the dragged row. */
    private void applyGapShifts() {
        if (dragRow == null) return;
        int span = dragRow.getHeight() + rowBottomMargin(dragRow);
        for (int i = 0; i < listView.getChildCount(); i++) {
            if (i == dragFrom) continue;
            View child = listView.getChildAt(i);
            float ty = 0f;
            if (dragTarget > dragFrom && i > dragFrom && i <= dragTarget) ty = -span;
            else if (dragTarget < dragFrom && i >= dragTarget && i < dragFrom) ty = span;
            child.setTranslationY(ty);
        }
    }

    private int rowBottomMargin(View v) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        return lp instanceof LinearLayout.LayoutParams ? ((LinearLayout.LayoutParams) lp).bottomMargin : 0;
    }

    private void endDrag(boolean commit) {
        if (!dragging) return;
        int from = dragFrom;
        int to = dragTarget;
        dragging = false;
        dragRow = null;
        dragFrom = -1;
        dragTarget = -1;
        if (listView.getParent() != null) listView.getParent().requestDisallowInterceptTouchEvent(false);
        if (commit && from >= 0 && to >= 0 && from != to && to < rows.size()) {
            ChatFolder moved = rows.remove(from);
            rows.add(to, moved);
            FoldersStore.saveAll(this, rows);
            FoldersSync.pushAsync(this);
        }
        rerender();
    }

    private View buildRow(ChatFolder f, int index, int total, UnreadFacts facts) {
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

        // Colored avatar: vector folder icon, emoji, or first letter.
        int avatarColor = parseColor(f.color);
        int avatarTint = contrastColor(avatarColor);
        GradientDrawable avatarBg = new GradientDrawable();
        avatarBg.setCornerRadius(dp(12));
        avatarBg.setColor(avatarColor);
        View avatar;
        if (FolderIcons.isVector(f.icon)) {
            FrameLayout box = new FrameLayout(this);
            box.setBackground(avatarBg);
            ImageView glyph = new ImageView(this);
            glyph.setImageDrawable(FolderIcons.drawable(this, f.icon, dp(22), avatarTint));
            box.addView(glyph, new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER));
            avatar = box;
        } else {
            TextView tv = new TextView(this);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(18f);
            tv.setText(f.icon.isEmpty() ? firstLetter(f.name) : f.icon);
            tv.setTextColor(avatarTint);
            tv.setBackground(avatarBg);
            avatar = tv;
        }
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
        int unread = unreadFor(f, facts);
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
        row.addView(delete, new LinearLayout.LayoutParams(dp(44), dp(48)));

        row.setOnClickListener(v -> {
            Intent i = new Intent(this, FolderEditActivity.class);
            i.putExtra(FolderEditActivity.EXTRA_FOLDER_ID, f.id);
            startActivity(i);
        });
        row.setOnLongClickListener(v -> {
            beginDrag(row, index);
            return true;
        });
        row.setOnTouchListener((v, e) -> onRowTouch(e));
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
        tv.setEnabled(!disabled);
        tv.setClickable(!disabled);
        tv.setOnClickListener(v -> { if (!disabled) onClick.run(); });
        tv.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(48)));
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

    private int unreadFor(ChatFolder f, UnreadFacts facts) {
        int unread = 0;
        for (Conversation c : facts.convs) {
            boolean archived = Boolean.TRUE.equals(facts.archived.get(c.peer));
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
