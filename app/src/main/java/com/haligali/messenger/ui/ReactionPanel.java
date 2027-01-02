package com.haligali.messenger.ui;

import androidx.annotation.Nullable;

import android.app.Activity;
import android.content.Context;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.GridLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.haligali.messenger.R;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.ui.modal.ModalUi;
import com.haligali.messenger.util.ReactionPrefs;

/**
 * Telegram-style reaction block inside the long-press message action sheet:
 * a tray with seven large quick emojis and a circular chevron that swaps the
 * action list for the full emoji grid. Picking any emoji reports through
 * {@link Pick}; the sheet itself dismisses after the callback.
 */
public final class ReactionPanel {

    public interface Pick {
        void onPick(String emoji);
    }

    /** Quick reactions, in the order of the reference (heart first). */
    static final String[] POPULAR = {
            "\u2764\uFE0F", // ❤️
            "\uD83D\uDC4D", // 👍
            "\uD83D\uDC4E", // 👎
            "\uD83D\uDD25", // 🔥
            "\uD83E\uDD70", // 🥰
            "\uD83D\uDC4F", // 👏
            "\uD83D\uDE01", // 😁
    };

    static final String[] ALL = {
            "\uD83D\uDE00", "\uD83D\uDE02", "\uD83D\uDE0D", "\uD83D\uDC4D", "\uD83D\uDD25",
            "\uD83C\uDF89", "\uD83D\uDE2E", "\uD83D\uDE22", "\uD83D\uDE4F", "\u2764\uFE0F",
            "\uD83E\uDD1D", "\uD83D\uDC4C", "\uD83D\uDE0E", "\uD83E\uDD14", "\uD83D\uDC4F",
            "\uD83D\uDC4E", "\uD83D\uDCAF", "\uD83E\uDD70", "\uD83D\uDE18", "\uD83D\uDE1C",
            "\uD83E\uDEE0", "\uD83E\uDD17", "\uD83D\uDE34", "\uD83D\uDE21", "\uD83D\uDE31",
            "\uD83E\uDD73", "\uD83E\uDD29", "\uD83D\uDE07", "\uD83E\uDD2A", "\uD83D\uDE2C",
            "\uD83D\uDE44", "\uD83D\uDE01", "\uD83D\uDE06", "\uD83D\uDE05", "\uD83E\uDD23",
            "\uD83D\uDE0A", "\uD83D\uDE09", "\uD83D\uDE0B", "\uD83D\uDE1B", "\uD83D\uDE1D",
            "\uD83D\uDE0F", "\uD83D\uDE0C", "\uD83D\uDE14", "\uD83D\uDE16", "\uD83E\uDDFA",
            "\uD83D\uDE29", "\uD83E\uDD7A", "\uD83D\uDE33", "\uD83D\uDE25", "\uD83D\uDE24",
            "\uD83D\uDE20", "\uD83D\uDC4B", "\uD83D\uDE4C", "\uD83E\uDEF6", "\u2764\uFE0F\u200D\uD83D\uDD25",
            "\uD83D\uDC94", "\uD83D\uDC99", "\uD83D\uDC9A", "\uD83D\uDDA4", "\uD83C\uDF82",
            "\uD83C\uDF39", "\uD83C\uDF7B", "\u26A1", "\u2728", "\uD83D\uDC40",
            "\uD83D\uDCA5", "\uD83C\uDF1F", "\uD83C\uDF08", "\u2600\uFE0F", "\uD83C\uDF19",
    };

    private ReactionPanel() {}

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density);
    }

    /** Emoji picker for the "Quick reaction" setting (Telegram Chat settings). */
    public static void showQuickReactionPicker(@Nullable final Activity activity, @Nullable final Runnable onPicked) {
        if (activity == null || activity.isFinishing()) return;
        View menu = activity.getLayoutInflater().inflate(R.layout.dialog_quick_reaction, null, false);
        ModalUi.styleCard(menu);
        final PopupWindow popup = new PopupWindow(menu,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, true);
        LinearLayout header = menu.findViewById(R.id.qrHeader);
        ModalUi.addCloseButton(header, popup::dismiss);
        GridLayout grid = menu.findViewById(R.id.qrGrid);
        if (grid == null) return;
        final Context ctx = activity;
        final String current = ReactionPrefs.getQuickReaction(ctx);
        java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
        all.add(current);
        for (String e : POPULAR) all.add(e);
        for (String e : ALL) all.add(e);
        for (final String emoji : all) {
            TextView tv = new TextView(ctx);
            tv.setText(emoji);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f);
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setSingleLine(true);
            tv.setPadding(0, 0, 0, 0);
            tv.setBackgroundResource(emoji.equals(current)
                    ? R.drawable.bg_reaction_emoji_selected
                    : R.drawable.bg_reaction_emoji);
            tv.setContentDescription(ctx.getString(R.string.reaction_pick, emoji));
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = 0;
            lp.height = dp(ctx, 46);
            lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            lp.setGravity(Gravity.FILL);
            tv.setLayoutParams(lp);
            tv.setOnClickListener(v -> {
                ReactionPrefs.setQuickReaction(ctx, emoji);
                popup.dismiss();
                if (onPicked != null) onPicked.run();
            });
            grid.addView(tv);
        }
        ModalUi.showCentered(activity, activity.getWindow().getDecorView(), menu, popup);
    }

    /** Populate the reaction tray and full grid in an inflated action sheet. */
    public static void attach(@Nullable View root, @Nullable Msg msg, @Nullable final Pick pick) {
        if (root == null || msg == null || pick == null) return;
        final LinearLayout bar = root.findViewById(R.id.reactionBar);
        if (bar == null) return;
        final Context ctx = bar.getContext();
        final String mine = msg.myReaction == null ? "" : msg.myReaction;
        bar.removeAllViews();

        // Telegram-style tray: the chosen quick reaction fills the first slot
        // (instead of the heart), the rest are the popular emoji.
        final String quick = ReactionPrefs.getQuickReaction(ctx);
        java.util.LinkedHashSet<String> tray = new java.util.LinkedHashSet<>();
        tray.add(quick);
        for (String p : POPULAR) {
            if (tray.size() >= POPULAR.length) break;
            tray.add(p);
        }
        for (final String emoji : tray) {
            TextView tv = new TextView(ctx);
            tv.setText(emoji);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 25f);
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setSingleLine(true);
            tv.setPadding(0, 0, 0, 0);
            tv.setBackgroundResource(emoji.equals(mine)
                    ? R.drawable.bg_reaction_emoji_selected
                    : R.drawable.bg_reaction_emoji);
            tv.setContentDescription(ctx.getString(R.string.reaction_pick, emoji));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            tv.setLayoutParams(lp);
            tv.setOnClickListener(v -> pick.onPick(emoji));
            bar.addView(tv);
        }

        final ImageButton expand = root.findViewById(R.id.reactionExpand);
        final View gridPage = root.findViewById(R.id.reactionGridPage);
        final View actionsScroll = root.findViewById(R.id.actionScroll);
        final GridLayout grid = root.findViewById(R.id.reactionGrid);

        if (expand != null && gridPage != null) {
            expand.setOnClickListener(v -> {
                boolean showGrid = gridPage.getVisibility() != View.VISIBLE;
                gridPage.setVisibility(showGrid ? View.VISIBLE : View.GONE);
                if (actionsScroll != null) {
                    actionsScroll.setVisibility(showGrid ? View.GONE : View.VISIBLE);
                }
                expand.animate().rotation(showGrid ? 180f : 0f).setDuration(180).start();
                expand.setContentDescription(ctx.getString(
                        showGrid ? R.string.reactions_close : R.string.reactions_all));
            });
        }

        if (grid != null && grid.getChildCount() == 0) {
            for (final String emoji : ALL) {
                TextView tv = new TextView(ctx);
                tv.setText(emoji);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f);
                tv.setGravity(Gravity.CENTER);
                tv.setIncludeFontPadding(false);
                tv.setSingleLine(true);
                tv.setPadding(0, 0, 0, 0);
                tv.setBackgroundResource(emoji.equals(mine)
                        ? R.drawable.bg_reaction_emoji_selected
                        : R.drawable.bg_reaction_emoji);
                tv.setContentDescription(ctx.getString(R.string.reaction_pick, emoji));
                GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
                lp.width = 0;
                lp.height = dp(ctx, 44);
                lp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
                lp.setGravity(Gravity.FILL);
                tv.setLayoutParams(lp);
                tv.setOnClickListener(v -> pick.onPick(emoji));
                grid.addView(tv);
            }
        }
    }
}
