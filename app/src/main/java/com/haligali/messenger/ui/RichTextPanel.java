package com.haligali.messenger.ui;

import androidx.annotation.Nullable;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import com.haligali.messenger.R;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Collapsible formatting toolbar above a composer.
 *
 * Collapsed it is a single compact "Aa" button. Expanded it shows the style
 * buttons and reflects the styles at the cursor.
 */
public final class RichTextPanel {

    private final RichEditText input;
    private final View root;
    private final View toggle;
    private final View scroll;
    private final Map<View, RichText.Style> styles = new LinkedHashMap<>();
    private boolean expanded;
    private ValueAnimator animator;

    private RichTextPanel(View root, RichEditText input, View toggle, View scroll) {
        this.root = root;
        this.input = input;
        this.toggle = toggle;
        this.scroll = scroll;
    }

    /** Bind the panel that lives above {@code input} inside {@code root}. */
    @Nullable public static RichTextPanel attach(@Nullable View root, @Nullable RichEditText input) {
        if (root == null || input == null) return null;
        View toggle = root.findViewById(R.id.formatToggle);
        View scroll = root.findViewById(R.id.formatScroll);
        if (toggle == null || scroll == null) return null;
        RichTextPanel panel = new RichTextPanel(root, input, toggle, scroll);
        panel.bind();
        return panel;
    }

    private void bind() {
        addButton(R.id.fmtBold, RichText.Style.BOLD);
        addButton(R.id.fmtItalic, RichText.Style.ITALIC);
        addButton(R.id.fmtUnderline, RichText.Style.UNDERLINE);
        addButton(R.id.fmtStrike, RichText.Style.STRIKE);
        addButton(R.id.fmtMono, RichText.Style.MONO);
        addButton(R.id.fmtCodeBlock, RichText.Style.CODE_BLOCK);
        addButton(R.id.fmtSpoiler, RichText.Style.SPOILER);
        addButton(R.id.fmtQuote, RichText.Style.QUOTE);
        addButton(R.id.fmtQuoteFold, RichText.Style.QUOTE_FOLD);

        View link = root.findViewById(R.id.fmtLink);
        if (link != null) {
            link.setOnClickListener(v -> {
                askLink();
                input.requestFocus();
                refresh();
            });
        }
        View plain = root.findViewById(R.id.fmtPlain);
        if (plain != null) {
            plain.setOnClickListener(v -> applyPlain());
        }

        toggle.setOnClickListener(v -> setExpanded(!expanded));
        toggle.setContentDescription(toggle.getContext().getString(R.string.format_expand));

        // Do not show this toolbar when text is selected: RichEditText already
        // adds the same formatting actions to Android's built-in selection
        // ActionMode (copy / select all / cut / paste ...). Keep that system
        // menu untouched and only use this panel's shortcut listener behind it.
        toggle.setVisibility(View.GONE);
        scroll.setVisibility(View.GONE);
        input.setSelectionListener((start, end) -> {
            refresh();
            if (expanded) collapse();
            toggle.setVisibility(View.GONE);
            scroll.setVisibility(View.GONE);
        });
        input.setShortcutListener(new RichEditText.ShortcutListener() {
            @Override public void onStyleShortcut(RichText.Style style) {
                applyStyle(style);
            }
            @Override public void onLinkShortcut() {
                askLink();
                refresh();
            }
            @Override public void onClearShortcut() {
                applyPlain();
            }
            @Override public void onEscape() {
                collapse();
            }
        });
        input.addTextChangedListener(new RichText.Watcher(input, this::refresh));
    }

    private void addButton(int id, final RichText.Style style) {
        View button = root.findViewById(id);
        if (button == null) return;
        styles.put(button, style);
        button.setOnClickListener(v -> applyStyle(style));
    }

    /** Apply a style to the selection, or to the last one when the focus moved away. */
    private void applyStyle(RichText.Style style) {
        int[] range = input.actionRange();
        RichText.toggle(input, style, range[0], range[1]);
        input.clearSavedSelection();
        input.requestFocus();
        refresh();
    }

    private void applyPlain() {
        int[] range = input.actionRange();
        RichText.clearFormatting(input, range[0], range[1]);
        input.clearSavedSelection();
        input.requestFocus();
        refresh();
    }

    /** Highlight the styles that are active at the caret or selection. */
    public void refresh() {
        for (Map.Entry<View, RichText.Style> entry : styles.entrySet()) {
            entry.getKey().setSelected(RichText.isActive(input, entry.getValue()));
        }
    }

    public boolean isExpanded() { return expanded; }

    public void collapse() { setExpanded(false); }

    public void setExpanded(final boolean expand) {
        if (expanded == expand) return;
        expanded = expand;
        if (animator != null) animator.cancel();

        int width = scroll.getWidth();
        if (width <= 0) width = root.getWidth();
        if (width <= 0) width = root.getResources().getDisplayMetrics().widthPixels;
        scroll.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final int target = expand && scroll.getMeasuredHeight() > 0
                ? scroll.getMeasuredHeight() : 0;
        final int from = scroll.getHeight() > 0 ? scroll.getHeight() : 0;

        scroll.setVisibility(View.VISIBLE);
        animator = ValueAnimator.ofInt(from, target);
        animator.setDuration(180);
        animator.addUpdateListener(a -> {
            int value = (int) a.getAnimatedValue();
            ViewGroup.LayoutParams lp = scroll.getLayoutParams();
            lp.height = value;
            scroll.setLayoutParams(lp);
            float fraction = target > 0 ? Math.min(1f, (float) value / target) : 0f;
            scroll.setAlpha(expand ? fraction : 1f - fraction);
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                ViewGroup.LayoutParams lp = scroll.getLayoutParams();
                if (expanded) {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    scroll.setAlpha(1f);
                } else {
                    scroll.setVisibility(View.GONE);
                    scroll.setAlpha(1f);
                }
                scroll.setLayoutParams(lp);
            }
        });
        animator.start();
        toggle.setSelected(expand);
        toggle.setContentDescription(toggle.getContext().getString(
                expand ? R.string.format_collapse : R.string.format_expand));
        if (expand) refresh();
    }

    private void askLink() {
        final int[] range = input.actionRange();
        final Context context = input.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * density);
        android.app.Dialog dialog = new android.app.Dialog(context);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.widget.LinearLayout root = new android.widget.LinearLayout(context);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        com.haligali.messenger.ui.modal.ModalUi.styleCard(root);
        android.widget.LinearLayout header = new android.widget.LinearLayout(context);
        header.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.TextView titleView = new android.widget.TextView(context);
        titleView.setText(com.haligali.messenger.R.string.format_link_title);
        titleView.setTextColor(androidx.core.content.ContextCompat.getColor(context, com.haligali.messenger.R.color.text_primary));
        titleView.setTextSize(20f);
        com.haligali.messenger.util.FontPrefs.applyStyle(titleView, android.graphics.Typeface.BOLD);
        header.addView(titleView, new android.widget.LinearLayout.LayoutParams(
                0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(header, dialog::dismiss);
        root.addView(header);
        final EditText field = new EditText(context);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setSingleLine(true);
        field.setHint(com.haligali.messenger.R.string.format_link_hint);
        field.setBackgroundResource(com.haligali.messenger.R.drawable.bg_field);
        int fpad = Math.round(12 * density);
        field.setPadding(fpad, fpad, fpad, fpad);
        android.widget.LinearLayout.LayoutParams fieldLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        fieldLp.topMargin = Math.round(14 * density);
        field.setLayoutParams(fieldLp);
        root.addView(field);
        android.widget.LinearLayout buttons = new android.widget.LinearLayout(context);
        buttons.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        buttons.setGravity(android.view.Gravity.END);
        android.widget.LinearLayout.LayoutParams buttonsLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        buttonsLp.topMargin = Math.round(14 * density);
        buttons.setLayoutParams(buttonsLp);
        android.widget.Button cancel = new android.widget.Button(context);
        cancel.setText(android.R.string.cancel);
        cancel.setAllCaps(false);
        cancel.setTextSize(15f);
        cancel.setBackgroundResource(com.haligali.messenger.R.drawable.bg_modal_button);
        int cpad = Math.round(18 * density);
        cancel.setPadding(cpad, 0, cpad, 0);
        cancel.setTextColor(androidx.core.content.ContextCompat.getColor(context, com.haligali.messenger.R.color.text_primary));
        cancel.setOnClickListener(v -> dialog.dismiss());
        android.widget.Button ok = new android.widget.Button(context);
        ok.setText(android.R.string.ok);
        ok.setAllCaps(false);
        ok.setTextSize(15f);
        com.haligali.messenger.util.FontPrefs.applyStyle(ok, android.graphics.Typeface.BOLD);
        ok.setTextColor(androidx.core.content.ContextCompat.getColor(context, com.haligali.messenger.R.color.hg_primary_text));
        ok.setBackgroundResource(com.haligali.messenger.R.drawable.bg_modal_button_primary);
        ok.setPadding(cpad, 0, cpad, 0);
        android.widget.LinearLayout.LayoutParams okLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, Math.round(44 * density));
        okLp.leftMargin = Math.round(10 * density);
        ok.setLayoutParams(okLp);
        ok.setOnClickListener(v -> {
            String url = field.getText().toString().trim();
            if (!url.isEmpty()) {
                String lower = url.toLowerCase(java.util.Locale.ROOT);
                if (!lower.startsWith("http://") && !lower.startsWith("https://")
                        && !lower.startsWith("mailto:")) {
                    url = "https://" + url;
                }
                RichText.applyLink(input, url, range[0], range[1]);
            }
            dialog.dismiss();
            input.clearSavedSelection();
            input.requestFocus();
            refresh();
        });
        android.widget.LinearLayout.LayoutParams cancelLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, Math.round(44 * density));
        cancel.setLayoutParams(cancelLp);
        buttons.addView(cancel);
        buttons.addView(ok);
        root.addView(buttons);
        dialog.setContentView(root);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            int w = Math.min(Math.round(360 * density),
                    (int) (context.getResources().getDisplayMetrics().widthPixels * 0.88f));
            dialog.getWindow().setLayout(w, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        field.requestFocus();
    }
}
