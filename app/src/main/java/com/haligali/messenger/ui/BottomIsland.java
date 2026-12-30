package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.app.Activity;
import android.content.Intent;
import android.graphics.PorterDuff;
import android.view.View;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

/** Shared bottom "island" nav. Call {@link #attach} from any tab activity. */
public final class BottomIsland {

    public static final int TAB_WALL = 0;
    public static final int TAB_CHATS = 1;
    public static final int TAB_SPACES = 2;
    public static final int TAB_BOTS = 3;
    /** Settings moved to the Chats header; -1 means no island tab is selected. */
    public static final int TAB_SETTINGS = -1;
    public static final int TAB_PROFILE = 4;

    private static final int[] TABS = {R.id.tabWall, R.id.tabChats, R.id.tabSpaces, R.id.tabBots};
    private static final int[] ICONS = {R.id.icWall, R.id.icChats, R.id.icSpaces, R.id.icBots};
    // Tabs are icon-only now; titles are kept for accessibility descriptions.
    private static final int[] TITLES = {R.string.tab_wall, R.string.tab_chats, R.string.communities_title, R.string.tab_bots};

    // Visible island geometry without the system navigation inset:
    // capsule 56dp + top padding 6dp + bottom padding 8dp.
    private static final int ISLAND_VISIBLE_DP = 56 + 6 + 8;
    // Extra gap between the last scrollable item and the island.
    private static final int CONTENT_GAP_DP = 12;

    /**
     * Content views registered per activity root for bottom clearance above the island.
     * Значения — WeakReference: сильная ссылка на дочерний View через parent chain
     * удерживала бы ключ (корень Activity) и не давала экрану собраться GC.
     */
    private static final WeakHashMap<View, List<WeakReference<View>>> CLEARANCE_CONTENT = new WeakHashMap<>();
    /** Last reported bottom window inset per activity root (for screens without an island). */
    private static final WeakHashMap<View, Integer> BOTTOM_INSETS = new WeakHashMap<>();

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
                    com.haligali.messenger.util.UiHaptics.tap(v);
                    a.startActivity(new Intent(a, GlobalSearchActivity.class));
                    applyTabTransition(a);
                });
            }
        }

        // Apply the selected icon pack to nav icons.
        setIcon(root, R.id.icWall, com.haligali.messenger.util.IconPack.navWall(a));
        setIcon(root, R.id.icChats, com.haligali.messenger.util.IconPack.navChats(a));
        setIcon(root, R.id.icSpaces, com.haligali.messenger.util.IconPack.navSpaces(a));
        applyProfileIcon(root);
        setIcon(root, R.id.back, com.haligali.messenger.util.IconPack.back(a));

        set(root, R.id.tabWall, () -> open(a, WallActivity.class));
        set(root, R.id.tabChats, () -> open(a, ChatsActivity.class));
        set(root, R.id.tabSpaces, () -> open(a, CommunitiesActivity.class));
        set(root, R.id.tabBots, () -> open(a, BotsActivity.class));
        // Settings lives in the Chats header next to favorites and downloads.
        set(root, R.id.btnSettings, () -> open(a, SettingsActivity.class));

        applyBadges(root);
        // The unread counter is drawn over the Chats icon. A clickable or
        // long-clickable badge swallows taps in the middle of the tab, so the
        // diagnostic long-press lives on the tab itself, not on the badge.
        View badge = root.findViewById(R.id.badgeChats);
        if (badge != null) {
            badge.setClickable(false);
            badge.setLongClickable(false);
            badge.setFocusable(false);
            if (badge.getParent() instanceof View) {
                View holder = (View) badge.getParent();
                holder.setClickable(false);
                holder.setLongClickable(false);
            }
        }
        View chatsTab = root.findViewById(R.id.tabChats);
        if (chatsTab != null) {
            chatsTab.setOnLongClickListener(v -> {
                com.haligali.messenger.util.UiHaptics.longPress(v);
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
        v.setOnClickListener(view -> {
            com.haligali.messenger.util.UiHaptics.tap(view);
            action.run();
        });
    }

    private static void setIcon(View root, int id, int drawableId) {
        if (drawableId == 0) return;
        View v = root.findViewById(id);
        if (v instanceof ImageView) ((ImageView) v).setImageResource(drawableId);
    }

    /** Selected state: only the icon is tinted, with no pill behind it. */
    private static void applySelection(Activity a, View root, int selectedTab) {
        // Reference palette: teal-green active icon, muted gray idle icons.
        int active = ContextCompat.getColor(a, R.color.chats_accent);
        int idle = ContextCompat.getColor(a, R.color.chats_icon_muted);

        for (int i = 0; i < TABS.length; i++) {
            boolean selected = i == selectedTab;
            View tab = root.findViewById(TABS[i]);
            ImageView icon = root.findViewById(ICONS[i]);

            if (tab != null) {
                tab.setSelected(selected);
                // Активная вкладка получает мягкую акцентную капсулу (Telegram/Discord-стиль).
                tab.setBackgroundResource(selected
                        ? R.drawable.bg_island_tab_selected : R.drawable.bg_tab_ripple);
            }
            if (icon != null) {
                // The profile tab can hold the user's photo: tinting it would paint over the face.
                if (i == TAB_PROFILE && icon.getDrawable() instanceof android.graphics.drawable.BitmapDrawable) {
                    icon.clearColorFilter();
                    icon.setAlpha(selected ? 1f : 0.85f);
                } else {
                    icon.setColorFilter(selected ? active : idle, PorterDuff.Mode.SRC_IN);
                    icon.setAlpha(selected ? 1f : 0.75f);
                }
                // Пружинный «поп» иконки при переключении вкладки.
                if (selected && lastSelectedTab != selectedTab) {
                    icon.setScaleX(0.82f);
                    icon.setScaleY(0.82f);
                    icon.animate().scaleX(1f).scaleY(1f).setDuration(240)
                            .setInterpolator(new android.view.animation.OvershootInterpolator(2.6f))
                            .start();
                } else if (!selected) {
                    icon.animate().cancel();
                    icon.setScaleX(1f);
                    icon.setScaleY(1f);
                }
            }
        }
        lastSelectedTab = selectedTab;
        if (pulseAnim != null) {
            pulseAnim.cancel();
            pulseAnim = null;
        }
        applyDescriptions(a, root);
    }

    private static ObjectAnimator pulseAnim;
    /** Какая вкладка была выбрана в прошлом attach — чтобы анимировать только смену. */
    private static int lastSelectedTab = Integer.MIN_VALUE;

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
            if (!com.haligali.messenger.data.ChatStore.isEventsPeer(c.peer)
                    && com.haligali.messenger.data.ChatStore.hasMention(c.peer)) { anyMention = true; break; }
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
            byte[] gif = com.haligali.messenger.util.ProfilePhoto.loadGifBytes(root.getContext());
            if (gif != null) {
                try { icon.setImageDrawable(new com.haligali.messenger.util.GifDrawable(gif)); }
                catch (Throwable t) { icon.setImageBitmap(photo); }
            } else {
                icon.setImageBitmap(photo);
            }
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
        // Формат счётчика (в т.ч. «99+») — в чистой логике, покрытой юнит-тестами.
        String label = com.haligali.messenger.miniapp.WidgetLayoutLogic.INSTANCE.badgeLabel(count);
        if (label != null) {
            tv.setVisibility(View.VISIBLE);
            tv.setText(label);
        } else {
            tv.setVisibility(View.GONE);
        }
    }

    private static void applyDescriptions(Activity a, View root) {
        int totalUnread = com.haligali.messenger.data.ChatStore.totalUnread();
        for (int i = 0; i < TABS.length; i++) {
            View tab = root.findViewById(TABS[i]);
            if (tab == null) continue;
            StringBuilder cd = new StringBuilder(a.getString(TITLES[i]));
            if (tab.isSelected()) cd.append(", ").append(a.getString(R.string.tab_selected));
            if (i == TAB_CHATS && totalUnread > 0) {
                cd.append(", ").append(a.getString(R.string.unread_count, totalUnread));
            }
            tab.setContentDescription(cd.toString());
        }
    }

    /**
     * Registers a scrollable content view whose last item must stay above the
     * floating bottom island and the system navigation bar. Padding is derived
     * from the real island height plus the navigation inset and a small gap, so
     * it follows gesture/3-button navigation, insets changes and font scale
     * instead of a hardcoded dp value.
     */
    public static void applyContentClearance(@NonNull Activity a, int contentViewId) {
        View root = a.findViewById(android.R.id.content);
        if (root == null) return;
        View content = root.findViewById(contentViewId);
        if (content == null) return;

        List<WeakReference<View>> views = CLEARANCE_CONTENT.get(root);
        if (views == null) {
            views = new ArrayList<>();
            CLEARANCE_CONTENT.put(root, views);
        }
        boolean already = false;
        for (WeakReference<View> ref : views) {
            if (ref.get() == content) { already = true; break; }
        }
        if (!already) views.add(new WeakReference<>(content));

        View island = root.findViewById(R.id.islandRoot);
        if (island == null) {
            // No island on this screen (profile settings). Reserve the island
            // height plus the live navigation inset so the last row still clears
            // the gesture/navigation bar.
            content.setOnApplyWindowInsetsListener((v, insets) -> {
                BOTTOM_INSETS.put(root, insets.getSystemWindowInsetBottom());
                updateContentClearance(a, root);
                return insets;
            });
            content.requestApplyInsets();
        }
        updateContentClearance(a, root);
    }

    /**
     * Reserves the island height as a bottom MARGIN on a scrolling container.
     *
     * <p>Padding is inert when the content is shorter than the screen: the
     * content stays top-anchored and its last rows still sit under the floating
     * island. Shrinking the viewport moves every row above the island, and a
     * longer list simply scrolls inside the smaller viewport.</p>
     */
    public static void applyBottomMarginClearance(@NonNull Activity a, int viewId) {
        View root = a.findViewById(android.R.id.content);
        if (root == null) return;
        View content = root.findViewById(viewId);
        if (content == null) return;
        final Runnable update = () -> {
            View island = root.findViewById(R.id.islandRoot);
            if (island == null) return;
            android.view.ViewGroup.LayoutParams lp = content.getLayoutParams();
            if (!(lp instanceof android.view.ViewGroup.MarginLayoutParams)) return;
            int height = island.getHeight();
            if (height <= 0) return;
            int margin = height + dp(a, CONTENT_GAP_DP);
            android.view.ViewGroup.MarginLayoutParams mlp =
                    (android.view.ViewGroup.MarginLayoutParams) lp;
            if (mlp.bottomMargin == margin) return;
            mlp.bottomMargin = margin;
            content.setLayoutParams(mlp);
        };
        View island = root.findViewById(R.id.islandRoot);
        if (island != null) {
            island.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> update.run());
        }
        content.post(update);
    }

    private static void updateContentClearance(Activity a, View root) {
        List<WeakReference<View>> views = CLEARANCE_CONTENT.get(root);
        if (views == null || views.isEmpty()) return;

        Integer storedInset = BOTTOM_INSETS.get(root);
        int bottomInset = storedInset == null ? 0 : storedInset;
        View island = root.findViewById(R.id.islandRoot);

        // The island root's own bottom padding already contains the navigation
        // inset (see applyInsets); add the gap only once.
        int islandHeight;
        if (island != null) {
            int fallbackPadding = (bottomInset > 0) ? 0 : dp(a, 6); // 14dp fallback vs 8dp inset
            int fallbackIsland = dp(a, ISLAND_VISIBLE_DP) + bottomInset + fallbackPadding;
            islandHeight = Math.max(island.getHeight(), fallbackIsland);
        } else {
            islandHeight = dp(a, ISLAND_VISIBLE_DP) + bottomInset;
        }
        int clearance = islandHeight + dp(a, CONTENT_GAP_DP);

        for (WeakReference<View> ref : views) {
            View content = ref == null ? null : ref.get();
            if (content == null) continue;
            if (content.getPaddingBottom() != clearance) {
                content.setPaddingRelative(content.getPaddingStart(), content.getPaddingTop(),
                        content.getPaddingEnd(), clearance);
            }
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
            BOTTOM_INSETS.put(root, bottom);
            int pad = bottom > 0 ? dp(a, 8) + bottom : fallback;
            v.setPaddingRelative(start, top, end, pad);
            updateContentClearance(a, root);
            return insets;
        });
        island.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) ->
                updateContentClearance(a, root));
        island.requestApplyInsets();
        updateContentClearance(a, root);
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
