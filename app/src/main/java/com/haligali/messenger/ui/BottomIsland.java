package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.app.Activity;
import android.content.Intent;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

/** Shared bottom "island" nav. Call {@link #attach} from any tab activity. */
public final class BottomIsland {

    public static final int TAB_WALL = 0;
    public static final int TAB_CHATS = 1;
    public static final int TAB_BOTS = 2;
    public static final int TAB_SETTINGS = 3;
    public static final int TAB_PROFILE = 4;

    private static final int[] TABS = {R.id.tabWall, R.id.tabChats, R.id.tabBots, R.id.tabSettings};
    private static final int[] ICONS = {R.id.icWall, R.id.icChats, R.id.icBots, R.id.icSettings};
    private static final int[] LABELS = {R.id.labelWall, R.id.labelChats, R.id.labelBots, R.id.labelSettings};
    private static final int[] INDICATORS = {R.id.indWall, R.id.indChats, R.id.indBots, R.id.indSettings};

    private BottomIsland() {}

    public static void updateBadges(@NonNull Activity a) {
        View root = a.findViewById(android.R.id.content);
        if (root != null) {
            applyBadges(root);
            applyProfileIcon(root);
            applyDescriptions(a, root);
        }
    }

    public static void attach(@NonNull final Activity a, int selectedTab) {
        View root = a.findViewById(android.R.id.content);
        if (root == null) return;

        // The round button beside the four-tab capsule is present on every
        // tab so the menu never changes width between screens: compose on
        // Chats, catalog search everywhere else (Bots included).
        View action = root.findViewById(R.id.newChat);
        if (action != null) {
            action.setVisibility(View.VISIBLE);
            if (a instanceof ChatsActivity) {
                if (action instanceof android.widget.ImageButton) {
                    ((android.widget.ImageButton) action).setImageResource(R.drawable.ic_chats_pencil);
                }
                action.setContentDescription(a.getString(R.string.new_chat));
            } else {
                if (action instanceof android.widget.ImageButton) {
                    ((android.widget.ImageButton) action).setImageResource(R.drawable.ic_search);
                }
                action.setContentDescription(a.getString(R.string.menu_search));
                action.setOnClickListener(v -> {
                    a.startActivity(new Intent(a, GlobalSearchActivity.class));
                    applyTabTransition(a);
                });
            }
        }

        // Apply the selected icon pack to nav icons.
        setIcon(root, R.id.icWall, com.haligali.messenger.util.IconPack.navWall(a));
        setIcon(root, R.id.icChats, com.haligali.messenger.util.IconPack.navChats(a));
        applyProfileIcon(root);
        setIcon(root, R.id.icSettings, com.haligali.messenger.util.IconPack.navSettings(a));
        setIcon(root, R.id.back, com.haligali.messenger.util.IconPack.back(a));

        set(root, R.id.tabWall, () -> open(a, WallActivity.class));
        set(root, R.id.tabChats, () -> open(a, ChatsActivity.class));
        set(root, R.id.tabBots, () -> open(a, BotsActivity.class));
        set(root, R.id.tabSettings, () -> open(a, SettingsActivity.class));

        applyBadges(root);
        // Long-press the chats badge: show exactly which peers make up the
        // unread total (diagnostics for a badge that will not clear).
        View badge = root.findViewById(R.id.badgeChats);
        if (badge != null) {
            badge.setOnLongClickListener(v -> {
                String text = com.haligali.messenger.data.ChatStore.unreadBreakdown();
                android.widget.Toast.makeText(a,
                        text.isEmpty() ? a.getString(R.string.unread_none) : text,
                        android.widget.Toast.LENGTH_LONG).show();
                return true;
            });
        }
        applySelection(a, root, selectedTab);
        applyInsets(a, root);
    }

    private static void set(View root, int id, Runnable action) {
        View v = root.findViewById(id);
        if (v == null) return;
        v.setOnClickListener(view -> action.run());
    }

    private static void setIcon(View root, int id, int drawableId) {
        if (drawableId == 0) return;
        View v = root.findViewById(id);
        if (v instanceof ImageView) ((ImageView) v).setImageResource(drawableId);
    }

    /** Selected state: tint, bold label, small pill and a subtle pulse on the icon. */
    private static void applySelection(Activity a, View root, int selectedTab) {
        // Reference palette: teal-green active icon, muted gray idle icons.
        int active = ContextCompat.getColor(a, R.color.chats_accent);
        int idle = ContextCompat.getColor(a, R.color.chats_icon_muted);

        for (int i = 0; i < TABS.length; i++) {
            boolean selected = i == selectedTab;
            View tab = root.findViewById(TABS[i]);
            ImageView icon = root.findViewById(ICONS[i]);
            TextView label = root.findViewById(LABELS[i]);
            View indicator = root.findViewById(INDICATORS[i]);

            if (tab != null) tab.setSelected(selected);
            if (icon != null) {
                // The profile tab can hold the user's photo: tinting it would paint over the face.
                if (i == TAB_PROFILE && icon.getDrawable() instanceof android.graphics.drawable.BitmapDrawable) {
                    icon.clearColorFilter();
                    icon.setAlpha(selected ? 1f : 0.9f);
                } else {
                    icon.setColorFilter(selected ? active : idle, PorterDuff.Mode.SRC_IN);
                    icon.setAlpha(selected ? 1f : 0.8f);
                }
            }
            if (label != null) {
                label.setTextColor(selected ? active : idle);
                label.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
                label.setAlpha(selected ? 1f : 0.8f);
            }
            // Active tab is expressed by the rounded capsule + accent icon; keep
            // legacy underline indicators out of the reference layout.
            if (indicator != null) indicator.setVisibility(View.GONE);
        }
        if (pulseAnim != null) {
            pulseAnim.cancel();
            pulseAnim = null;
        }
        applyDescriptions(a, root);
    }

    private static ObjectAnimator pulseAnim;

    private static void pulse(View root, int iconId) {
        View v = root.findViewById(iconId);
        if (v == null) return;
        if (pulseAnim != null) {
            pulseAnim.cancel();
            pulseAnim = null;
        }
        ObjectAnimator anim = ObjectAnimator.ofPropertyValuesHolder(v,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.18f, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.18f, 1f));
        anim.setDuration(900);
        anim.setRepeatCount(ObjectAnimator.INFINITE);
        anim.setInterpolator(new AccelerateDecelerateInterpolator());
        anim.start();
        pulseAnim = anim;
    }

    private static void applyBadges(View root) {
        int total = com.haligali.messenger.data.ChatStore.totalUnread();
        setBadge(root, R.id.badgeChats, total);

        boolean anyMention = false;
        for (com.haligali.messenger.model.Conversation c : com.haligali.messenger.data.ChatStore.conversations()) {
            if (com.haligali.messenger.data.ChatStore.hasMention(c.peer)) { anyMention = true; break; }
        }
        View m = root.findViewById(R.id.badgeChatsMention);
        if (m != null) m.setVisibility(anyMention && total > 0 ? View.VISIBLE : View.GONE);
    }

    /**
     * The profile tab shows the user's own photo when one is set, and a person
     * icon otherwise. Called on attach and on every badge refresh (onResume), so
     * a new photo picked in profile settings appears as soon as the user returns.
     */
    private static void applyProfileIcon(View root) {
        ImageView icon = root.findViewById(R.id.headerProfileAvatar);
        if (icon == null) return;
        android.graphics.Bitmap photo = com.haligali.messenger.util.ProfilePhoto.load(root.getContext());
        if (photo != null) {
            icon.setBackgroundResource(R.drawable.bg_chats_avatar_button);
            icon.setPadding(0, 0, 0, 0);
            icon.setImageBitmap(photo);
            icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
            icon.setClipToOutline(true);
            icon.clearColorFilter();
        } else {
            int pad = (int) (12 * root.getResources().getDisplayMetrics().density);
            icon.setBackgroundResource(R.drawable.bg_chats_avatar_button);
            icon.setPadding(pad, pad, pad, pad);
            icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            icon.setImageResource(com.haligali.messenger.util.IconPack.navProfile(root.getContext()));
            icon.setColorFilter(ContextCompat.getColor(root.getContext(),
                    R.color.chats_text_primary), PorterDuff.Mode.SRC_IN);
            icon.setAlpha(1f);
        }
    }

    public static void openProfile(@NonNull Activity a) {
        String jid = com.haligali.messenger.XmppManager.get(a).ownBareJid();
        Intent i = new Intent(a, ProfileActivity.class);
        i.putExtra(ProfileActivity.EXTRA_JID, jid);
        i.putExtra(ProfileActivity.EXTRA_TITLE, com.haligali.messenger.XmppManager.displayName(jid));
        a.startActivity(i);
        applyTabTransition(a);
    }

    private static void setBadge(View root, int id, int count) {
        View v = root.findViewById(id);
        if (!(v instanceof TextView)) return;
        TextView tv = (TextView) v;
        if (count > 0) {
            tv.setVisibility(View.VISIBLE);
            tv.setText(count > 99 ? "99+" : String.valueOf(count));
        } else {
            tv.setVisibility(View.GONE);
        }
    }

    private static void applyDescriptions(Activity a, View root) {
        int totalUnread = com.haligali.messenger.data.ChatStore.totalUnread();
        for (int i = 0; i < TABS.length; i++) {
            View tab = root.findViewById(TABS[i]);
            TextView label = root.findViewById(LABELS[i]);
            if (tab == null || label == null) continue;
            StringBuilder cd = new StringBuilder(label.getText());
            if (tab.isSelected()) cd.append(", ").append(a.getString(R.string.tab_selected));
            if (i == TAB_CHATS && totalUnread > 0) {
                cd.append(", ").append(a.getString(R.string.unread_count, totalUnread));
            }
            tab.setContentDescription(cd.toString());
        }
    }

    /**
     * Keep the island above the gesture/navigation bar. The XML padding is the
     * no-inset fallback; when insets are available we use 8 dp + the inset.
     */
    private static void applyInsets(final Activity a, View root) {
        final View island = root.findViewById(R.id.islandRoot);
        if (island == null) return;
        final int start = island.getPaddingStart();
        final int top = island.getPaddingTop();
        final int end = island.getPaddingEnd();
        final int fallback = dp(a, 14);
        island.setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = insets.getSystemWindowInsetBottom();
            int pad = bottom > 0 ? dp(a, 8) + bottom : fallback;
            v.setPaddingRelative(start, top, end, pad);
            return insets;
        });
        island.requestApplyInsets();
    }

    private static int dp(Activity a, int value) {
        return (int) (value * a.getResources().getDisplayMetrics().density);
    }

    private static void open(Activity a, Class<? extends Activity> target) {
        if (a.getClass().equals(target)) return; // already here
        Intent i = new Intent(a, target);
        i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        a.startActivity(i);
        applyTabTransition(a);
        com.haligali.messenger.util.DiagLog.i("NAV", "tab open " + target.getSimpleName());
    }

    /**
     * Cross-fade between island tabs. Each tab is its own activity, so without
     * an explicit transition Android either cuts hard (REORDER_TO_FRONT often
     * has no animation at all) or shows the system slide, which read as a
     * freeze. The fade keeps the old screen visible while the new one is being
     * built, then dissolves into it.
     */
    private static void applyTabTransition(Activity a) {
        try {
            a.overridePendingTransition(R.anim.hg_tab_enter, R.anim.hg_tab_exit);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("NAV", "tab transition failed: " + t);
        }
    }

    /** Same transition when a tab screen leaves (back arrow / system back). */
    public static void finishWithTransition(@Nullable Activity a) {
        if (a == null) return;
        a.finish();
        try {
            a.overridePendingTransition(R.anim.hg_tab_enter, R.anim.hg_tab_exit);
        } catch (Throwable ignored) {}
    }
}
