package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import androidx.appcompat.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.graphics.ColorUtils;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.Article;
import com.haligali.messenger.util.DraftStore;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.MediaStore;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import com.haligali.messenger.util.Str;

/**
 * Full-screen article editor for channel posts.
 *
 * The body is a real document editor (Quill) inside a local WebView page, so
 * every style is visible while typing: headings look like headings, lists look
 * like lists. The title stays a native field above the page. On send the page
 * returns plain HTML in the app's small safe subset.
 */
public class ArticleEditorActivity extends BaseActivity {

    public static final String EXTRA_PEER = "peer";
    public static final String EXTRA_CHANNEL = "channel";

    private static final String DRAFT_SEP = "\u001F";
    private static final String EDITOR_URL = "file:///android_asset/article_editor/index.html";

    /** Ready-made article: headings, photo, links, quote, lists and a form. */
    private static final String SAMPLE_TITLE = "Hydra: тестовая статья";
    private static final String SAMPLE_BODY =
            "<h1>Заголовок первого уровня</h1>"
            + "<p>Это <strong>тестовая статья</strong>. В ней есть <em>курсив</em>, "
            + "<u>подчёркивание</u> и <s>зачёркивание</s>. Откройте её в канале и проверьте вид.</p>"
            + "<img src='https://images.unsplash.com/photo-1506744038136-46273834b3fb?w=1200'>"
            + "<p><em>Фото: Unsplash.</em></p>"
            + "<h2>Ссылки</h2>"
            + "<p>Код приложения: <a href='https://github.com/HakunaMaruna/hydra'>github.com/HakunaMaruna/hydra</a>. "
            + "Редактор сделан по образцу <a href='https://quilljs.com'>quilljs.com</a>.</p>"
            + "<h2>Цитата</h2>"
            + "<blockquote>Хороший канал — это не громкие заголовки, а понятный текст.</blockquote>"
            + "<h2>Списки</h2>"
            + "<ul><li>Заголовки H1 и H2</li><li>Фотография и ссылки</li><li>Цитата и списки</li></ul>"
            + "<ol><li>Откройте статью</li><li>Нажмите кнопки внизу</li><li>Отправьте статью в канал</li></ol>"
            + "<h2>Таблица и кнопки</h2>"
            + "<table class=\"hg-table\"><tr><th>День</th><th>Время</th></tr><tr><td>Пн</td><td>12:00</td></tr><tr><td>Вт</td><td>13:00</td></tr></table>"
            + "<p><a class=\"hg-btn\" href=\"https://hydrachat.online\" data-color=\"#5A6270\">Скачать</a>  <a class=\"hg-btn\" href=\"https://github.com/HakunaMaruna/hydra-mobile-app\" data-color=\"#2E9B5F\">GitHub</a></p>"
            + "<h2>Форма заявки</h2>"
            + "<p>☐ Имя<br>☐ Почта<br>☐ Комментарий</p>"
            + "<p><strong>Проверьте:</strong> статья должна читаться с телефона без прокрутки вбок.</p>";

    private String peer;
    private EditText titleInput;
    private WebView bodyView;
    private View counterBox;
    private TextView counterWords;
    private TextView counterChars;
    private ImageButton sendButton;
    private View toolbarView;
    private View panelView;
    private View formatPopup;
    private TextView formatToggle;
    private ImageButton collapseButton;
    private final Map<String, TextView> formatButtons = new HashMap<>();
    private ActivityResultLauncher<String> photoPicker;
    private ActivityResultLauncher<String[]> filePicker;
    private boolean zenMode;
    private boolean imeVisible;
    private boolean bodyFocused;
    private boolean uploading;
    private String pendingInsertJs;

    private String bodyHtml = "";
    private int bodyWords;
    private int bodyChars;
    private String pendingDraft;
    private boolean pageReady;
    private boolean sent;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        photoPicker = registerForActivityResult(new ActivityResultContracts.GetContent(),
                uri -> { if (uri != null) insertPhoto(uri); });
        filePicker = registerForActivityResult(new ActivityResultContracts.OpenDocument(),
                uri -> { if (uri != null) insertFile(uri); });
        peer = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_PEER);
        if (peer == null || peer.trim().isEmpty()) {
            finish();
            return;
        }
        setContentView(R.layout.activity_article_editor);

        titleInput = findViewById(R.id.articleTitle);
        bodyView = findViewById(R.id.articleBody);
        counterBox = findViewById(R.id.articleCounterBox);
        counterWords = findViewById(R.id.articleCounterWords);
        counterChars = findViewById(R.id.articleCounterChars);
        sendButton = findViewById(R.id.articleSend);
        toolbarView = findViewById(R.id.articleToolbar);
        panelView = findViewById(R.id.articleBottomPanel);
        if (savedInstanceState != null) zenMode = savedInstanceState.getBoolean("hg_zen", false);
        wireToolbar();
        if (collapseButton != null) {
            collapseButton.setOnClickListener(v -> { zenMode = !zenMode; applyChrome(); });
        }
        bodyView.setOnFocusChangeListener((v, hasFocus) -> { bodyFocused = hasFocus; applyChrome(); });
        View root = findViewById(R.id.articleRoot);
        if (root != null) {
            ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
                boolean now = insets.isVisible(WindowInsetsCompat.Type.ime());
                if (now != imeVisible) { imeVisible = now; applyChrome(); }
                return insets;
            });
            ViewCompat.requestApplyInsets(root);
        }
        applyChrome();

        View close = findViewById(R.id.articleClose);
        if (close != null) close.setOnClickListener(v -> finish());
        if (sendButton != null) sendButton.setOnClickListener(v -> send());
        View sample = findViewById(R.id.articleSample);
        if (sample != null) sample.setOnClickListener(v -> applySample());
        View clear = findViewById(R.id.articleClear);
        if (clear != null) clear.setOnClickListener(v -> clearEditor());

        titleInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { updateCounter(); }
        });

        readDraft();
        updateCounter();
        setUpEditor();
    }

    // ------------------------------------------------------------ editor page

    private void setUpEditor() {
        WebSettings settings = bodyView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setTextZoom(100);

        bodyView.setBackgroundColor(ContextCompat.getColor(this, R.color.screen_bg));
        bodyView.setVerticalScrollBarEnabled(false);
        bodyView.addJavascriptInterface(new Bridge(), "AndroidEditor");
        bodyView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onJsPrompt(WebView view, String url, String message,
                                                String defaultValue, JsPromptResult result) {
                final EditText input = new EditText(ArticleEditorActivity.this);
                input.setText(defaultValue == null ? "" : defaultValue);
                input.setSingleLine(true);
                input.setHint("https://");
                final boolean[] done = {false};
                AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(ArticleEditorActivity.this)
                        .setTitle(message)
                        .setView(input)
                        .setPositiveButton(android.R.string.ok, (d, w) -> {
                            done[0] = true;
                            result.confirm(input.getText().toString().trim());
                        })
                        .setNegativeButton(android.R.string.cancel, (d, w) -> {
                            done[0] = true;
                            result.cancel();
                        })
                        .create();
                dialog.setOnDismissListener(d -> {
                    if (!done[0]) result.cancel();
                });
                dialog.show();
                return true;
            }
        });
        bodyView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return openExternalUri(request == null ? null : request.getUrl());
            }

            @SuppressWarnings("deprecation")
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openExternalUri(url == null ? null : Uri.parse(url));
            }

            @Override public void onPageFinished(WebView view, String url) {
                pageReady = true;
                view.evaluateJavascript("window.__init(" + JSONObject.quote(
                        getString(R.string.article_body_hint)) + ", " + JSONObject.quote(themeJson()) + ")", null);
                if (pendingDraft != null) {
                    setBodyHtml(pendingDraft);
                    pendingDraft = null;
                }
                if (pendingInsertJs != null) {
                    view.evaluateJavascript(pendingInsertJs, null);
                    pendingInsertJs = null;
                }
            }
        });
        bodyView.loadUrl(EDITOR_URL);
    }

    /**
     * The editor page is local and never navigates the WebView to remote
     * content. External links are handed to another app only when their scheme
     * is in the SafeUrl allowlist (http/https/mailto/tel); everything else,
     * including javascript:/file:/intent:/content:, is blocked.
     */
    private boolean openExternalUri(Uri uri) {
        if (uri == null) return true;
        String safe = com.haligali.messenger.util.SafeUrl.normalizeExternal(uri.toString());
        if (safe != null) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(safe));
                i.addCategory(Intent.CATEGORY_BROWSABLE);
                startActivity(i);
            } catch (Throwable ignored) {}
        }
        return true;
    }

    /** Colours of the article page, so it matches the screen in light and dark mode. */
    private String themeJson() {
        int accent = ContextCompat.getColor(this, R.color.hg_primary);
        int surface = ColorUtils.blendARGB(ContextCompat.getColor(this, R.color.screen_bg),
                ContextCompat.getColor(this, R.color.text_primary), 0.06f);
        try {
            JSONObject json = new JSONObject();
            json.put("bg", hex(ContextCompat.getColor(this, R.color.screen_bg)));
            json.put("surface", hex(surface));
            json.put("field", hex(ContextCompat.getColor(this, R.color.hg_surface_2)));
            json.put("fg", hex(ContextCompat.getColor(this, R.color.text_primary)));
            json.put("muted", hex(ContextCompat.getColor(this, R.color.text_secondary)));
            json.put("accent", hex(accent));
            json.put("line", rgba(ContextCompat.getColor(this, R.color.text_secondary), 0.16f));
            return json.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String hex(int color) {
        return String.format(Locale.US, "#%06X", 0xFFFFFF & color);
    }

    private static String rgba(int color, float alpha) {
        return String.format(Locale.US, "rgba(%d,%d,%d,%.2f)",
                Color.red(color), Color.green(color), Color.blue(color), alpha);
    }

    /** Fill the editor with the ready-made test article. */
    private void applySample() {
        titleInput.setText(SAMPLE_TITLE);
        setBodyHtml(SAMPLE_BODY);
    }

    /** Wipe title/body/draft so the editor opens empty next time. */
    private void clearEditor() {
        pendingDraft = null;
        titleInput.setText("");
        bodyHtml = "";
        bodyWords = 0;
        bodyChars = 0;
        setBodyHtml("");
        DraftStore.clear(this, draftKey());
        updateCounter();
        Toast.makeText(this, R.string.article_cleared, Toast.LENGTH_SHORT).show();
    }

    private boolean isSampleContent() {
        try {
            return SAMPLE_TITLE.equals(titleInput.getText().toString().trim())
                    && RichText.toPlain(bodyHtml).trim()
                            .equals(RichText.toPlain(SAMPLE_BODY).trim());
        } catch (Throwable t) {
            return false;
        }
    }

    private void setBodyHtml(String html) {
        if (bodyView == null) return;
        String safe = com.haligali.messenger.util.HtmlSanitizer.sanitize(html);
        if (!pageReady) {
            pendingDraft = safe;
            return;
        }
        bodyView.evaluateJavascript("window.__setHtml(" + JSONObject.quote(safe) + ")", null);
    }

    private final class Bridge {
        @JavascriptInterface
        public void onFormats(@NonNull final String json) {
            runOnUiThread(() -> {
                try { applyFormats(new JSONObject(json)); } catch (Throwable ignored) {}
            });
        }

        @JavascriptInterface
        public void onChange(@Nullable final String html, final int words, final int chars) {
            runOnUiThread(() -> {
                bodyHtml = html == null ? "" : html;
                bodyWords = Math.max(0, words);
                bodyChars = Math.max(0, chars);
                updateCounter();
            });
        }
    }

    // ------------------------------------------------------------ drafts

    private String draftKey() { return peer + "#article"; }

    private void readDraft() {
        String draft = DraftStore.get(this, draftKey());
        if (draft == null || draft.isEmpty()) return;
        int sep = draft.indexOf(DRAFT_SEP);
        if (sep < 0) {
            titleInput.setText(draft);
            return;
        }
        titleInput.setText(draft.substring(0, sep));
        pendingDraft = draft.substring(sep + 1);
    }

    private boolean hasContent() {
        return titleInput.getText().toString().trim().length() > 0
                || bodyWords > 0
                || bodyChars > 0;
    }

    private void saveDraft() {
        if (sent) return;
        // The built-in sample is not a user draft: don't restore it on reopen.
        if (!hasContent() || isSampleContent()) {
            DraftStore.clear(this, draftKey());
            return;
        }
        DraftStore.save(this, draftKey(),
                titleInput.getText().toString().trim() + DRAFT_SEP + bodyHtml.trim());
    }

    @Override protected void onPause() {
        saveDraft();
        super.onPause();
    }

    @Override public void onBackPressed() {
        if (hasContent() && !sent) {
            saveDraft();
            Toast.makeText(this, R.string.article_draft_saved, Toast.LENGTH_SHORT).show();
        }
        super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (bodyView != null) {
            bodyView.removeJavascriptInterface("AndroidEditor");
            bodyView.destroy();
        }
        super.onDestroy();
    }

    // ------------------------------------------------------------ toolbar / chrome

    private void wireToolbar() {
        bindFormat("bold", R.id.tbBold, null);
        bindFormat("italic", R.id.tbItalic, null);
        bindFormat("underline", R.id.tbUnderline, null);
        bindFormat("strike", R.id.tbStrike, null);
        bindFormat("blockquote", R.id.tbQuote, null);
        bindFormat("link", R.id.tbLink, null);
        bindFormat("undo", R.id.tbUndo, null);
        bindFormat("redo", R.id.tbRedo, null);
        bindFormat("clean", R.id.tbClean, null);
        bindFormat("header", R.id.tbH1, "1");
        bindFormat("header", R.id.tbH2, "2");
        bindFormat("list", R.id.tbBullet, "'bullet'");
        bindFormat("list", R.id.tbOrdered, "'ordered'");
        TextView u = findViewById(R.id.tbUnderline);
        if (u != null) u.setPaintFlags(u.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        TextView s = findViewById(R.id.tbStrike);
        if (s != null) s.setPaintFlags(s.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        View photo = findViewById(R.id.tbPhoto);
        if (photo != null) photo.setOnClickListener(v -> {
            if (!uploading && photoPicker != null) photoPicker.launch("image/*");
        });
        View file = findViewById(R.id.tbFile);
        if (file != null) file.setOnClickListener(v -> {
            if (!uploading && filePicker != null) filePicker.launch(new String[]{"*/*"});
        });
        View table = findViewById(R.id.tbTable);
        if (table != null) table.setOnClickListener(v -> showInsertTableDialog());
        View buttons = findViewById(R.id.tbButtons);
        if (buttons != null) buttons.setOnClickListener(v -> showInsertButtonsDialog());
        formatPopup = findViewById(R.id.articleFormatPopup);
        formatToggle = findViewById(R.id.tbFormat);
        if (formatToggle != null && formatPopup != null) formatToggle.setOnClickListener(v -> {
            boolean show = formatPopup.getVisibility() != View.VISIBLE;
            formatPopup.setVisibility(show ? View.VISIBLE : View.GONE);
            formatToggle.setTextColor(ContextCompat.getColor(this,
                    show ? R.color.hg_primary_text : R.color.text_primary));
        });
        View formatBox = findViewById(R.id.tbFormatBox);
        if (formatBox != null && formatToggle != null)
            formatBox.setOnClickListener(v -> formatToggle.performClick());
    }

    private void bindFormat(String cmd, int viewId, String valLiteral) {
        TextView b = findViewById(viewId);
        if (b == null) return;
        String key = valLiteral == null ? cmd : cmd + ":" + valLiteral.replace("'", "");
        formatButtons.put(key, b);
        final String js = "window.__format(" + JSONObject.quote(cmd)
                + (valLiteral == null ? ")" : "," + valLiteral + ")");
        b.setOnClickListener(v -> jsCall(js));
    }

    private void jsCall(String js) {
        if (bodyView == null) return;
        // WebView methods must run on the UI thread; media inserts call this
        // from the upload background thread.
        runOnUiThread(() -> {
            if (bodyView == null) return;
            if (pageReady) bodyView.evaluateJavascript(js, null);
            else pendingInsertJs = js;
        });
    }

    /** Zen toggle hides title + formatting bar + counter; an open keyboard
     *  while writing the body additionally hides the title. */
    private void applyChrome() {
        if (titleInput == null) return;
        boolean hideTitle = zenMode || (imeVisible && bodyFocused);
        titleInput.setVisibility(hideTitle ? View.GONE : View.VISIBLE);
        if (toolbarView != null) toolbarView.setVisibility(zenMode ? View.GONE : View.VISIBLE);
        if (zenMode && formatPopup != null) {
            formatPopup.setVisibility(View.GONE);
            if (formatToggle != null) formatToggle.setTextColor(
                    ContextCompat.getColor(this, R.color.text_primary));
        }
        refreshCounterVisibility();
        if (collapseButton != null) {
            collapseButton.setRotation(zenMode ? 180f : 0f);
            collapseButton.setContentDescription(
                    getString(zenMode ? R.string.article_expand : R.string.article_collapse));
        }
        // In zen the pill shrinks to just the send button (bottom-right);
        // expanded it spans the same width as the title field again.
        if (panelView != null) {
            android.view.ViewGroup.LayoutParams lp = panelView.getLayoutParams();
            if (lp instanceof android.widget.LinearLayout.LayoutParams) {
                android.widget.LinearLayout.LayoutParams llp =
                        (android.widget.LinearLayout.LayoutParams) lp;
                if (zenMode) {
                    lp.width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
                    llp.gravity = android.view.Gravity.END;
                } else {
                    lp.width = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
                    llp.gravity = android.view.Gravity.START;
                }
                panelView.setLayoutParams(lp);
            }
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("hg_zen", zenMode);
    }

    private void applyFormats(JSONObject fmt) {
        if (fmt == null) return;
        setActive("bold", fmt.optBoolean("bold"));
        setActive("italic", fmt.optBoolean("italic"));
        setActive("underline", fmt.optBoolean("underline"));
        setActive("strike", fmt.optBoolean("strike"));
        setActive("blockquote", fmt.optBoolean("blockquote"));
        setActive("link", fmt.optBoolean("link"));
        setActive("header:1", fmt.optInt("header", 0) == 1);
        setActive("header:2", fmt.optInt("header", 0) == 2);
        String list = fmt.optString("list", "");
        setActive("list:bullet", "bullet".equals(list));
        setActive("list:ordered", "ordered".equals(list));
    }

    private void setActive(String key, boolean active) {
        TextView b = formatButtons.get(key);
        if (b == null) return;
        b.setTextColor(ContextCompat.getColor(this,
                active ? R.color.hg_primary_text : R.color.text_primary));
    }

    // ------------------------------------------------------------ media insert

    private void showInsertTableDialog() {
        final EditText rows = new EditText(this);
        rows.setHint(getString(R.string.article_table_rows));
        rows.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        rows.setText("3");
        final EditText cols = new EditText(this);
        cols.setHint(getString(R.string.article_table_cols));
        cols.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        cols.setText("2");
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(rows);
        box.addView(cols);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.article_table_insert)
                .setView(box)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    int r = parseInt(rows.getText().toString(), 3);
                    int c = parseInt(cols.getText().toString(), 2);
                    r = Math.max(1, Math.min(12, r));
                    c = Math.max(1, Math.min(6, c));
                    jsCall("window.__insertTable(" + r + "," + c + ")");
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showInsertButtonsDialog() {
        final String[] layouts = {
                getString(R.string.article_button_layout_1),
                getString(R.string.article_button_layout_2),
                getString(R.string.article_button_layout_1_1),
                getString(R.string.article_button_layout_3),
                getString(R.string.article_button_layout_2_1)
        };
        final String[] layoutKeys = {"1", "row2", "col2", "col3", "row2col1"};
        final int[] layoutCount = {1, 2, 2, 3, 3};

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad / 2, pad, 0);
        scroll.addView(root);

        final android.widget.Spinner layoutSpinner = new android.widget.Spinner(this);
        android.widget.ArrayAdapter<String> la = new android.widget.ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, layouts);
        la.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        layoutSpinner.setAdapter(la);
        root.addView(label(getString(R.string.article_button_layout)));
        root.addView(layoutSpinner);

        final String[] colorNames = {Str.get(R.string.editor_color_blue), Str.get(R.string.editor_color_green), Str.get(R.string.editor_color_dark), Str.get(R.string.editor_color_red), Str.get(R.string.editor_color_white)};
        final String[] colorValues = {"#5A6270", "#2E9B5F", "#1C2230", "#E35D5D", "#FFFFFF"};

        final EditText[] texts = new EditText[3];
        final EditText[] links = new EditText[3];
        final android.widget.Spinner[] colors = new android.widget.Spinner[3];
        final android.widget.LinearLayout[] blocks = new android.widget.LinearLayout[3];

        for (int i = 0; i < 3; i++) {
            android.widget.LinearLayout block = new android.widget.LinearLayout(this);
            block.setOrientation(android.widget.LinearLayout.VERTICAL);
            block.setPadding(0, pad / 2, 0, 0);
            root.addView(block);
            blocks[i] = block;
            block.addView(label(Str.get(R.string.editor_button_label, i + 1)));

            EditText t = new EditText(this);
            t.setHint(getString(R.string.article_button_text));
            t.setSingleLine(true);
            block.addView(t);
            texts[i] = t;

            EditText l = new EditText(this);
            l.setHint(getString(R.string.article_button_link));
            l.setSingleLine(true);
            l.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI);
            block.addView(l);
            links[i] = l;

            android.widget.Spinner cs = new android.widget.Spinner(this);
            android.widget.ArrayAdapter<String> ca = new android.widget.ArrayAdapter<>(this,
                    android.R.layout.simple_spinner_item, colorNames);
            ca.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            cs.setAdapter(ca);
            block.addView(label(getString(R.string.article_button_color)));
            block.addView(cs);
            colors[i] = cs;
        }

        final Runnable applyLayoutVisibility = () -> {
            int idx = layoutSpinner.getSelectedItemPosition();
            int count = (idx >= 0 && idx < layoutCount.length) ? layoutCount[idx] : 1;
            for (int i = 0; i < 3; i++) blocks[i].setVisibility(i < count ? View.VISIBLE : View.GONE);
        };
        layoutSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(android.widget.AdapterView<?> parent, View view, int position, long id) { applyLayoutVisibility.run(); }
            @Override public void onNothingSelected(android.widget.AdapterView<?> parent) { applyLayoutVisibility.run(); }
        });
        applyLayoutVisibility.run();

        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.article_buttons_title)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    int idx = layoutSpinner.getSelectedItemPosition();
                    if (idx < 0) idx = 0;
                    String layout = layoutKeys[idx];
                    int count = layoutCount[idx];
                    try {
                        org.json.JSONArray arr = new org.json.JSONArray();
                        for (int i = 0; i < count; i++) {
                            String text = texts[i].getText().toString().trim();
                            String link = links[i].getText().toString().trim();
                            if (text.isEmpty()) continue;
                            if (link.isEmpty()) link = "https://";
                            String safeLink = com.haligali.messenger.util.SafeUrl.normalizeExternal(link);
                            if (safeLink == null) {
                                Toast.makeText(this, Str.get(R.string.article_invalid_link), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            int cIdx = colors[i].getSelectedItemPosition();
                            String color = (cIdx >= 0 && cIdx < colorValues.length) ? colorValues[cIdx] : colorValues[0];
                            org.json.JSONObject o = new org.json.JSONObject();
                            o.put("text", text);
                            o.put("url", safeLink);
                            o.put("color", color);
                            arr.put(o);
                        }
                        if (arr.length() == 0) {
                            Toast.makeText(this, R.string.article_button_text, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        jsCall("window.__insertButtons(" + JSONObject.quote(layout) + "," + JSONObject.quote(arr.toString()) + ")");
                    } catch (Throwable t) {
                        Toast.makeText(this, Str.get(R.string.err_generic), Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        tv.setTextSize(13f);
        return tv;
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return def; }
    }

    private void insertPhoto(Uri uri) {
        if (uploading) return;
        uploading = true;
        showUploadProgress(0);
        new Thread(() -> {
            try {
                Uri src = MediaStore.compressImage(this, uri, 1600, 82);
                String url = MediaStore.uploadPlain(this, src, pct -> runOnUiThread(() -> {
                    showUploadProgress(pct);
                }));
                jsCall("window.__insertImage(" + JSONObject.quote(url) + ")");
            } catch (Throwable t) {
                final String raw = t.getMessage() == null ? "" : t.getMessage();
                final String reason = raw.length() > 160 ? raw.substring(0, 160) : raw;
                try { DiagLog.e("ARTICLE", "insert failed: " + android.util.Log.getStackTraceString(t)); } catch (Throwable ignored) {}
                runOnUiThread(() -> Toast.makeText(
                        ArticleEditorActivity.this,
                        getString(R.string.article_insert_failed) + (reason.isEmpty() ? "" : ": " + reason),
                        Toast.LENGTH_LONG).show());
            } finally {
                uploading = false;
                runOnUiThread(ArticleEditorActivity.this::updateCounter);
            }
        }, "article-photo").start();
    }

    private void insertFile(Uri uri) {
        if (uploading) return;
        uploading = true;
        final String name = MediaStore.guessName(this, uri, MediaStore.KIND_FILE);
        showUploadProgress(0);
        new Thread(() -> {
            try {
                String url = MediaStore.uploadPlain(this, uri, pct -> runOnUiThread(() -> {
                    showUploadProgress(pct);
                }));
                jsCall("window.__insertFile(" + JSONObject.quote(url) + ","
                        + JSONObject.quote(name) + ")");
            } catch (Throwable t) {
                final String raw = t.getMessage() == null ? "" : t.getMessage();
                final String reason = raw.length() > 160 ? raw.substring(0, 160) : raw;
                try { DiagLog.e("ARTICLE", "insert failed: " + android.util.Log.getStackTraceString(t)); } catch (Throwable ignored) {}
                runOnUiThread(() -> Toast.makeText(
                        ArticleEditorActivity.this,
                        getString(R.string.article_insert_failed) + (reason.isEmpty() ? "" : ": " + reason),
                        Toast.LENGTH_LONG).show());
            } finally {
                uploading = false;
                runOnUiThread(ArticleEditorActivity.this::updateCounter);
            }
        }, "article-file").start();
    }

    private void refreshCounterVisibility() {
        if (counterBox == null) return;
        boolean show = !zenMode && (uploading || bodyChars > 0);
        counterBox.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void showUploadProgress(int pct) {
        if (counterWords != null)
            counterWords.setText(getString(R.string.article_uploading, pct));
        if (counterChars != null) counterChars.setText("");
        refreshCounterVisibility();
    }

    private void updateCounter() {
        refreshCounterVisibility();
        if (uploading) return;
        if (counterWords != null)
            counterWords.setText(bodyChars > 0 ? getString(R.string.article_counter_words, bodyWords) : "");
        if (counterChars != null)
            counterChars.setText(bodyChars > 0 ? getString(R.string.article_counter_chars, bodyChars) : "");
    }

    // ------------------------------------------------------------ send

    private void send() {
        if (bodyView == null || !pageReady) {
            sendHtml(bodyHtml);
            return;
        }
        bodyView.evaluateJavascript("window.__html ? window.__html() : ''", value ->
                sendHtml(jsonString(value)));
    }

    private static String jsonString(String raw) {
        if (raw == null || raw.equals("null")) return "";
        try {
            return new org.json.JSONArray("[" + raw + "]").getString(0);
        } catch (Throwable t) {
            return "";
        }
    }

    private void sendHtml(String html) {
        if (uploading) {
            // Photo/file is still uploading: posting now would publish the
            // article without the media that is about to be inserted.
            Toast.makeText(this, R.string.article_wait_upload, Toast.LENGTH_SHORT).show();
            return;
        }
        String title = titleInput.getText().toString().trim();
        String body = com.haligali.messenger.util.HtmlSanitizer.sanitize(html).trim();
        if (title.isEmpty() && RichText.toPlain(body).trim().isEmpty()) {
            Toast.makeText(this, R.string.article_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        final String text = Article.build(title, body);
        if (sendButton != null) sendButton.setEnabled(false);
        new Thread(() -> {
            String[] err = new String[1];
            boolean ok;
            try {
                ok = XmppManager.get(this).sendChannelMessage(peer, text, false, err);
            } catch (Throwable t) {
                ok = false;
                err[0] = t == null ? "" : String.valueOf(t.getMessage());
            }
            final boolean success = ok;
            final String reason = (err[0] == null) ? "" : err[0].trim();
            runOnUiThread(() -> {
                if (!success) {
                    if (sendButton != null) sendButton.setEnabled(true);
                    String msg = getString(R.string.article_send_failed);
                    if (!reason.isEmpty()) msg = msg + ": " + reason;
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                    return;
                }
                sent = true;
                DraftStore.clear(this, draftKey());
                Toast.makeText(this, R.string.article_sent, Toast.LENGTH_SHORT).show();
                finish();
            });
        }, "article-send").start();
    }
}
