package com.haligali.messenger.ui;

import androidx.annotation.NonNull;

import android.content.Context;
import android.text.Editable;
import android.util.AttributeSet;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;

import androidx.appcompat.widget.AppCompatEditText;

import com.haligali.messenger.R;

/**
 * EditText that reports selection changes, keeps the last selection and handles
 * formatting shortcuts.
 *
 * The system selection menu gets extra style items. The last non-empty selection
 * is remembered, so a style still lands on the right word after the menu or the
 * panel takes the focus away from the field.
 */
public class RichEditText extends AppCompatEditText {

    public interface SelectionListener {
        void onSelectionChanged(int start, int end);
    }

    public interface ShortcutListener {
        void onStyleShortcut(RichText.Style style);
        void onLinkShortcut();
        void onClearShortcut();
        void onEscape();
    }

    private static final int MENU_BOLD = 0x0F01;
    private static final int MENU_ITALIC = 0x0F02;
    private static final int MENU_UNDERLINE = 0x0F03;
    private static final int MENU_STRIKE = 0x0F04;
    private static final int MENU_MONO = 0x0F05;
    private static final int MENU_CODE = 0x0F06;
    private static final int MENU_SPOILER = 0x0F07;
    private static final int MENU_QUOTE = 0x0F08;
    private static final int MENU_LINK = 0x0F09;
    private static final int MENU_PLAIN = 0x0F0A;

    private SelectionListener selectionListener;
    private ShortcutListener shortcutListener;
    private int savedStart = -1;
    private int savedEnd = -1;

    public RichEditText(Context context) {
        super(context);
        installSelectionMenu();
    }

    public RichEditText(Context context, AttributeSet attrs) {
        super(context, attrs);
        installSelectionMenu();
    }

    @Override public void setText(CharSequence text, android.widget.TextView.BufferType type) {
        super.setText(text, type);
        try {
            if (getText() instanceof Editable) RichText.makeEditorQuotesBarOnly(getText());
        } catch (Throwable ignored) {}
    }

    public RichEditText(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        installSelectionMenu();
    }

    public void setSelectionListener(@NonNull SelectionListener listener) {
        this.selectionListener = listener;
    }

    public void setShortcutListener(@NonNull ShortcutListener listener) {
        this.shortcutListener = listener;
    }

    // ------------------------------------------------------------ last selection

    public boolean hasSavedSelection() {
        return savedStart >= 0 && savedEnd > savedStart;
    }

    public int getSavedSelectionStart() { return savedStart; }

    public int getSavedSelectionEnd() { return savedEnd; }

    public void clearSavedSelection() {
        savedStart = -1;
        savedEnd = -1;
    }

    /** Put the remembered selection back, so a style applies to the same word. */
    public void restoreSavedSelection() {
        if (!hasSavedSelection()) return;
        Editable text = getText();
        if (text == null) return;
        int a = Math.min(savedStart, text.length());
        int b = Math.min(savedEnd, text.length());
        if (b > a) setSelection(a, b);
    }

    /** Range for a panel or menu action: the selection, else the saved one, else the caret. */
    public int[] actionRange() {
        int s = getSelectionStart();
        int e = getSelectionEnd();
        if (s >= 0 && e >= 0 && s != e) {
            return new int[]{Math.min(s, e), Math.max(s, e)};
        }
        if (hasSavedSelection()) {
            return new int[]{savedStart, savedEnd};
        }
        int caret = s < 0 ? 0 : s;
        return new int[]{caret, caret};
    }

    @Override protected void onSelectionChanged(int selStart, int selEnd) {
        super.onSelectionChanged(selStart, selEnd);
        if (selStart >= 0 && selEnd >= 0 && selStart != selEnd) {
            savedStart = Math.min(selStart, selEnd);
            savedEnd = Math.max(selStart, selEnd);
        }
        if (selectionListener != null) selectionListener.onSelectionChanged(selStart, selEnd);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        boolean handled = super.onTouchEvent(event);
        if (event.getActionMasked() == MotionEvent.ACTION_UP) {
            int s = getSelectionStart();
            int e = getSelectionEnd();
            if (s >= 0 && s == e) clearSavedSelection();
        }
        return handled;
    }

    // ------------------------------------------------------------ selection menu

    private void installSelectionMenu() {
        setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            @Override public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                addItem(menu, MENU_BOLD, R.string.format_name_bold, 100, true);
                addItem(menu, MENU_ITALIC, R.string.format_name_italic, 101, true);
                addItem(menu, MENU_UNDERLINE, R.string.format_name_underline, 102, true);
                addItem(menu, MENU_STRIKE, R.string.format_name_strike, 103, true);
                addItem(menu, MENU_MONO, R.string.format_name_mono, 104, false);
                addItem(menu, MENU_CODE, R.string.format_name_code, 105, false);
                addItem(menu, MENU_SPOILER, R.string.format_name_spoiler, 106, false);
                addItem(menu, MENU_QUOTE, R.string.format_name_quote, 107, false);
                addItem(menu, MENU_LINK, R.string.format_name_link, 108, false);
                addItem(menu, MENU_PLAIN, R.string.format_name_plain, 109, false);
                return true;
            }

            @Override public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return false;
            }

            @Override public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                int id = item.getItemId();
                restoreSavedSelection();
                if (shortcutListener != null) {
                    if (id == MENU_LINK) {
                        shortcutListener.onLinkShortcut();
                    } else if (id == MENU_PLAIN) {
                        shortcutListener.onClearShortcut();
                    } else {
                        RichText.Style style = styleFor(id);
                        if (style != null) shortcutListener.onStyleShortcut(style);
                    }
                }
                mode.finish();
                return true;
            }

            @Override public void onDestroyActionMode(ActionMode mode) {
            }
        });
    }

    private static MenuItem addItem(Menu menu, int id, int titleRes, int order, boolean asAction) {
        MenuItem item = menu.add(Menu.NONE, id, order, titleRes);
        if (asAction) item.setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);
        return item;
    }

    private static RichText.Style styleFor(int id) {
        switch (id) {
            case MENU_BOLD: return RichText.Style.BOLD;
            case MENU_ITALIC: return RichText.Style.ITALIC;
            case MENU_UNDERLINE: return RichText.Style.UNDERLINE;
            case MENU_STRIKE: return RichText.Style.STRIKE;
            case MENU_MONO: return RichText.Style.MONO;
            case MENU_CODE: return RichText.Style.CODE_BLOCK;
            case MENU_SPOILER: return RichText.Style.SPOILER;
            case MENU_QUOTE: return RichText.Style.QUOTE;
            default: return null;
        }
    }

    // ------------------------------------------------------------ shortcuts

    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (shortcutListener != null && keyCode == KeyEvent.KEYCODE_ESCAPE) {
            shortcutListener.onEscape();
            return true;
        }
        if (shortcutListener != null && (event.isCtrlPressed() || event.isMetaPressed())) {
            boolean shift = event.isShiftPressed();
            switch (keyCode) {
                case KeyEvent.KEYCODE_B:
                    if (!shift) { shortcutListener.onStyleShortcut(RichText.Style.BOLD); return true; }
                    break;
                case KeyEvent.KEYCODE_I:
                    if (!shift) { shortcutListener.onStyleShortcut(RichText.Style.ITALIC); return true; }
                    break;
                case KeyEvent.KEYCODE_U:
                    if (!shift) { shortcutListener.onStyleShortcut(RichText.Style.UNDERLINE); return true; }
                    break;
                case KeyEvent.KEYCODE_X:
                    if (shift) { shortcutListener.onStyleShortcut(RichText.Style.STRIKE); return true; }
                    break;
                case KeyEvent.KEYCODE_M:
                    if (shift) { shortcutListener.onStyleShortcut(RichText.Style.MONO); return true; }
                    break;
                case KeyEvent.KEYCODE_K:
                    if (!shift) { shortcutListener.onLinkShortcut(); return true; }
                    break;
                default:
                    break;
            }
        }
        return super.onKeyDown(keyCode, event);
    }
}
