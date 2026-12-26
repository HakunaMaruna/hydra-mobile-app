package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.miniapp.CatalogApi;
import com.haligali.messenger.miniapp.MiniAppRegistry;
import com.haligali.messenger.miniapp.MiniAppWidgets;
import com.haligali.messenger.miniapp.WidgetManifest;
import com.haligali.messenger.miniapp.WidgetRegistry;
import com.haligali.messenger.util.BotFavorites;
import com.haligali.messenger.util.DiagLog;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.haligali.messenger.util.Str;

/**
 * Детальная карточка элемента каталога (бот или мини-приложение).
 * Получает {@link BotsActivity.BotEntry} через extra EXTRA_ENTRY, затем догружает
 * свежие данные из {@code GET /api/v1/catalog/{id}} (статистика, скриншоты,
 * отзывы, распределение оценок) и привязывает действия к серверу.
 */
public class CatalogDetailActivity extends BaseActivity {
    public static final String EXTRA_ENTRY = "catalog_entry";

    private static final String[] REPORT_REASONS = { "spam", "illegal", "fraud", "other" };
    private static final int[] REPORT_LABELS = {
            R.string.report_spam, R.string.report_illegal, R.string.report_fraud, R.string.report_other
    };

    private BotsActivity.BotEntry entry;
    @Nullable private CatalogApi.CatalogDetail detail;
    private boolean loadingDetail;
    private boolean detailFailed;
    private boolean sendingReview;
    private boolean destroyed;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView titleView, subtitleView, ownerView, typeBadge, iconView, ratingSummary;
    private TextView statRating, statRatingLabel, statInstalls, statInstallsLabel, statComments;
    private TextView descriptionView, tagsLabel, screenshotsLabel, reviewsLabel, reviewsLoading;
    private ImageView photoView;
    private LinearLayout badgesRow, ratingRow, tagsRow, screenshotsRow, reviewsContainer;
    private HorizontalScrollView tagsScroll, screenshotsScroll;
    private Button cta, btnAdd, btnWidget;
    // Один раз догружаем каталог виджетов, если его ещё нет в памяти.
    private boolean widgetsRefreshRequested;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_catalog_detail);

        entry = (BotsActivity.BotEntry) getIntent().getSerializableExtra(EXTRA_ENTRY);
        if (entry == null) {
            finish();
            return;
        }

        titleView = findViewById(R.id.title);
        subtitleView = findViewById(R.id.subtitle);
        ownerView = findViewById(R.id.owner);
        typeBadge = findViewById(R.id.typeBadge);
        iconView = findViewById(R.id.icon);
        photoView = findViewById(R.id.photo);
        ratingSummary = findViewById(R.id.ratingSummary);
        statRating = findViewById(R.id.statRating);
        statRatingLabel = findViewById(R.id.statRatingLabel);
        statInstalls = findViewById(R.id.statInstalls);
        statInstallsLabel = findViewById(R.id.statInstallsLabel);
        statComments = findViewById(R.id.statComments);
        descriptionView = findViewById(R.id.description);
        tagsLabel = findViewById(R.id.tagsLabel);
        screenshotsLabel = findViewById(R.id.screenshotsLabel);
        reviewsLabel = findViewById(R.id.reviewsLabel);
        reviewsLoading = findViewById(R.id.reviewsLoading);
        badgesRow = findViewById(R.id.badgesRow);
        ratingRow = findViewById(R.id.ratingRow);
        tagsRow = findViewById(R.id.tagsRow);
        screenshotsRow = findViewById(R.id.screenshotsRow);
        reviewsContainer = findViewById(R.id.reviewsContainer);
        tagsScroll = findViewById(R.id.tagsScroll);
        screenshotsScroll = findViewById(R.id.screenshotsScroll);
        cta = findViewById(R.id.cta);
        btnAdd = findViewById(R.id.btnAdd);
        btnWidget = findViewById(R.id.btnWidget);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        findViewById(R.id.btnShare).setOnClickListener(v -> shareItem());
        findViewById(R.id.btnReport).setOnClickListener(v -> showReportDialog());
        findViewById(R.id.btnWriteReview).setOnClickListener(v -> showReviewDialog());

        bindAll();
        loadDetail(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (entry != null) {
            // После возврата из мини-приложения/чата состояние установки могло измениться.
            bindCta();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        super.onDestroy();
    }

    // ---------------- data loading ----------------

    private void loadDetail(boolean showLoading) {
        if (entry == null) return;
        final String id = entry.name;
        loadingDetail = true;
        detailFailed = false;
        if (showLoading && detail == null) {
            reviewsLoading.setText(R.string.detail_reviews_loading);
            reviewsLoading.setOnClickListener(null);
            reviewsLoading.setVisibility(View.VISIBLE);
            reviewsContainer.setVisibility(View.GONE);
        }
        CatalogApi.INSTANCE.fetchDetail(this, id, d -> {
            if (destroyed) return;
            loadingDetail = false;
            detailFailed = d == null;
            if (d != null) {
                detail = d;
                mergeDetailItem(d.item);
            }
            bindAll();
        });
    }

    /** Переносит свежие серверные поля в локальную запись, чтобы все блоки были согласованы. */
    private void mergeDetailItem(CatalogApi.CatalogItem it) {
        if (it == null || entry == null) return;
        if (!TextUtils.isEmpty(it.title)) {
            entry.displayName = it.title;
        }
        if (!TextUtils.isEmpty(it.subtitle)) entry.subtitle = it.subtitle;
        if (!TextUtils.isEmpty(it.description)) {
            entry.description = it.description;
            entry.about = it.description;
        }
        if (!TextUtils.isEmpty(it.owner)) entry.owner = it.owner;
        if (!TextUtils.isEmpty(it.category)) entry.category = it.category;
        if (!TextUtils.isEmpty(it.photo)) entry.photoUrl = it.photo;
        if (!TextUtils.isEmpty(it.url)) entry.url = it.url;
        if (!it.badges.isEmpty()) {
            entry.badges.clear();
            entry.badges.addAll(it.badges);
        }
        if (!it.tags.isEmpty()) {
            entry.tags.clear();
            entry.tags.addAll(it.tags);
        }
        if (!it.screenshots.isEmpty()) {
            entry.screenshots.clear();
            entry.screenshots.addAll(it.screenshots);
        }
        entry.installsCount = it.installsCount;
        entry.installs = it.installsCount;
        entry.users = it.usersCount;
        if (it.ratingCount > 0 && it.ratingAvg > 0) {
            entry.ratingAvg = it.ratingAvg;
            entry.ratingCount = it.ratingCount;
        }
        entry.commentsCount = it.commentsCount;
        entry.installed = it.installed || entry.installed;
        entry.myRating = it.myRating > 0 ? it.myRating : entry.myRating;
    }

    // ---------------- binding ----------------

    private void bindAll() {
        if (entry == null || destroyed) return;
        final String name = displayName();
        titleView.setText(name);

        boolean isMiniapp = isMiniapp();
        boolean isWidget = isWidget();
        subtitleView.setText(!TextUtils.isEmpty(entry.subtitle) ? entry.subtitle : categoryLabel(entry.category));
        subtitleView.setVisibility(TextUtils.isEmpty(entry.subtitle) && TextUtils.isEmpty(categoryLabel(entry.category))
                ? View.GONE : View.VISIBLE);

        typeBadge.setText(isWidget ? R.string.detail_type_widget
                : (isMiniapp ? R.string.detail_type_miniapp : R.string.detail_type_bot));
        typeBadge.setBackgroundResource(isWidget ? R.drawable.tag_widget
                : (isMiniapp ? R.drawable.tag_miniapp : R.drawable.tag_bot));

        String owner = entry.owner == null ? "" : entry.owner.trim();
        if (!owner.isEmpty()) {
            ownerView.setText(getString(R.string.detail_owner) + " · " + owner);
            ownerView.setVisibility(View.VISIBLE);
        } else {
            ownerView.setVisibility(View.GONE);
        }

        bindPhoto(name);
        bindBadges();
        bindMetrics();
        bindDescription();
        bindTags();
        bindScreenshots();
        bindCta();
        bindRatingRow();
        bindReviews();
    }

    private boolean isMiniapp() {
        return "miniapp".equalsIgnoreCase(entry.type);
    }

    private boolean isWidget() {
        return "widget".equalsIgnoreCase(entry.type);
    }

    private String displayName() {
        return TextUtils.isEmpty(entry.displayName) ? entry.name : entry.displayName;
    }

    private void bindPhoto(String name) {
        String letter = name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase(Locale.getDefault());
        iconView.setText(letter);
        // Официальные боты и mini app BotFather используют общий бренд-аватар;
        // он же — запасной вариант, если photo URL не задан или не загрузился.
        final int sysRes = com.haligali.messenger.util.AvatarStore.systemBotAvatarRes(entry.jid);
        final int fallbackRes = sysRes != 0
                ? sysRes
                : com.haligali.messenger.util.AvatarStore.systemBotAvatarRes(entry.name);
        String url = entry.photoUrl == null ? "" : entry.photoUrl.trim();
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            if (fallbackRes != 0) {
                photoView.setImageResource(fallbackRes);
                photoView.setVisibility(View.VISIBLE);
                iconView.setVisibility(View.GONE);
            } else {
                photoView.setVisibility(View.GONE);
                iconView.setVisibility(View.VISIBLE);
            }
            return;
        }
        if (url.equals(photoView.getTag()) && photoView.getVisibility() == View.VISIBLE) return;
        photoView.setTag(url);
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(7000);
                c.setReadTimeout(10000);
                c.connect();
                if (c.getResponseCode() != 200) return;
                byte[] bytes = readAllBytes(c.getInputStream(), 1_500_000);
                Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                if (bmp == null) return;
                ui.post(() -> {
                    if (destroyed || !url.equals(photoView.getTag())) return;
                    photoView.setImageBitmap(bmp);
                    photoView.setVisibility(View.VISIBLE);
                    iconView.setVisibility(View.GONE);
                });
            } catch (Exception e) {
                DiagLog.w("CATALOG", "detail photo load failed: " + e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
        }, "catalog-detail-photo").start();
    }

    private void bindBadges() {
        badgesRow.removeAllViews();
        if (entry.badges == null || entry.badges.isEmpty()) {
            badgesRow.setVisibility(View.GONE);
            return;
        }
        int shown = 0;
        for (String key : entry.badges) {
            String label = badgeLabel(key);
            if (TextUtils.isEmpty(label)) continue;
            boolean accent = "recommended".equals(key) || "featured".equals(key);
            TextView chip = new TextView(this);
            chip.setText(label);
            chip.setTextSize(11f);
            chip.setSingleLine(true);
            chip.setIncludeFontPadding(false);
            chip.setBackgroundResource(accent ? R.drawable.bg_badge_soft : R.drawable.bg_badge_neutral);
            chip.setTextColor(getColor(accent ? R.color.hg_primary_text : R.color.text_secondary));
            chip.setPadding(dp(9), dp(4), dp(9), dp(4));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(6), 0);
            chip.setLayoutParams(lp);
            badgesRow.addView(chip);
            shown++;
        }
        badgesRow.setVisibility(shown == 0 ? View.GONE : View.VISIBLE);
    }

    private String badgeLabel(String key) {
        if (key == null) return null;
        switch (key) {
            case "recommended": return getString(R.string.shelf_recommended);
            case "popular": return getString(R.string.shelf_popular);
            case "new": return getString(R.string.shelf_new);
            case "trend": return getString(R.string.badge_trend);
            case "featured": return getString(R.string.badge_featured);
            default: return null;
        }
    }

    private String categoryLabel(String raw) {
        if (raw == null) return "";
        String c = raw.trim();
        if (c.isEmpty()) return "";
        switch (c.toLowerCase(Locale.ROOT)) {
            case "utilities": return getString(R.string.category_utilities);
            case "finance": return getString(R.string.category_finance);
            case "infrastructure": return getString(R.string.category_infrastructure);
            case "entertainment": return getString(R.string.category_entertainment);
            case "productivity": return getString(R.string.category_productivity);
            case "education": return getString(R.string.category_education);
            case "games": return getString(R.string.category_games);
            default: return c;
        }
    }

    private void bindMetrics() {
        int installs = installsShown(entry);
        int commentsTotal = detail != null ? detail.commentsTotal
                : (entry.commentsCount > 0 ? entry.commentsCount : countComments());
        boolean hasRating = entry.ratingCount > 0 && entry.ratingAvg >= 0;

        statRating.setText(hasRating ? "★ " + formatRating(entry.ratingAvg) : "—");
        statRatingLabel.setText(hasRating
                ? getResources().getQuantityString(R.plurals.bot_ratings_count, entry.ratingCount, entry.ratingCount)
                : getString(R.string.detail_rating));

        statInstalls.setText(installs > 0 ? formatCount(installs) : "—");
        statInstallsLabel.setText(R.string.detail_installs);

        statComments.setText(commentsTotal > 0 ? formatCount(commentsTotal) : "—");

        if (hasRating) {
            ratingSummary.setText("★ " + formatRating(entry.ratingAvg) + " · "
                    + getResources().getQuantityString(R.plurals.bot_ratings_count, entry.ratingCount, entry.ratingCount));
            ratingSummary.setTextColor(getColor(R.color.text_primary));
        } else {
            ratingSummary.setText(R.string.bot_no_ratings);
            ratingSummary.setTextColor(getColor(R.color.text_secondary));
        }
    }

    private void bindDescription() {
        String desc = !TextUtils.isEmpty(entry.description) ? entry.description
                : (!TextUtils.isEmpty(entry.about) ? entry.about : "");
        descriptionView.setText(TextUtils.isEmpty(desc) ? getString(R.string.bot_stats_empty) : desc.trim());
    }

    private void bindTags() {
        tagsRow.removeAllViews();
        List<String> chips = new ArrayList<>();
        String cat = categoryLabel(entry.category);
        if (!cat.isEmpty()) chips.add(cat);
        if (entry.tags != null) {
            for (String tag : entry.tags) {
                if (tag == null) continue;
                String t = tag.trim();
                if (t.isEmpty() || "app".equalsIgnoreCase(t)) continue;
                if (!chips.contains(t)) chips.add(t);
            }
        }
        if (chips.isEmpty()) {
            tagsLabel.setVisibility(View.GONE);
            tagsScroll.setVisibility(View.GONE);
            return;
        }
        tagsLabel.setVisibility(View.VISIBLE);
        tagsScroll.setVisibility(View.VISIBLE);
        for (String label : chips) {
            TextView chip = new TextView(this);
            chip.setText(label);
            chip.setTextSize(12f);
            chip.setSingleLine(true);
            chip.setIncludeFontPadding(false);
            chip.setBackgroundResource(R.drawable.bg_badge_neutral);
            chip.setTextColor(getColor(R.color.text_secondary));
            chip.setPadding(dp(10), dp(5), dp(10), dp(5));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(6), 0);
            chip.setLayoutParams(lp);
            tagsRow.addView(chip);
        }
    }

    private void bindScreenshots() {
        screenshotsRow.removeAllViews();
        List<String> shots = entry.screenshots == null ? new ArrayList<>() : entry.screenshots;
        if (shots.isEmpty()) {
            screenshotsLabel.setVisibility(View.GONE);
            screenshotsScroll.setVisibility(View.GONE);
            return;
        }
        screenshotsLabel.setVisibility(View.VISIBLE);
        screenshotsScroll.setVisibility(View.VISIBLE);
        int w = dp(148);
        int h = dp(263);
        int m = dp(8);
        int shown = 0;
        for (String raw : shots) {
            if (raw == null || raw.trim().isEmpty()) continue;
            final String url = raw.trim();
            ImageView iv = new ImageView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
            lp.setMargins(0, 0, m, 0);
            iv.setLayoutParams(lp);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundResource(R.drawable.bg_input);
            iv.setClipToOutline(true);
            iv.setTag(url);
            screenshotsRow.addView(iv);
            shown++;
            new Thread(() -> {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(7000);
                    c.setReadTimeout(10000);
                    c.connect();
                    if (c.getResponseCode() != 200) return;
                    byte[] bytes = readAllBytes(c.getInputStream(), 2_000_000);
                    Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (bmp == null) return;
                    ui.post(() -> {
                        if (destroyed || !url.equals(iv.getTag())) return;
                        iv.setImageBitmap(bmp);
                    });
                } catch (Exception e) {
                    DiagLog.d("catalog", "screenshot load failed: " + e.getMessage());
                } finally {
                    if (c != null) c.disconnect();
                }
            }, "catalog-shot").start();
            if (shown >= 8) break;
        }
        if (shown == 0) {
            screenshotsLabel.setVisibility(View.GONE);
            screenshotsScroll.setVisibility(View.GONE);
        }
    }

    private void bindCta() {
        if (entry == null || destroyed) return;
        btnWidget.setVisibility(View.GONE);
        btnWidget.setOnClickListener(null);
        boolean isApp = isMiniapp();
        if (isWidget()) {
            // Виджет открывается как мини-приложение (WebView с JS-мостом Hydra).
            btnAdd.setVisibility(View.GONE);
            cta.setText(R.string.cta_run);
            cta.setOnClickListener(v -> WidgetRegistry.openOrFallback(
                    this, entry.name, displayName(), entry.openUrl, entry.url));
        } else if (isApp) {
            boolean installed = MiniAppRegistry.INSTANCE.isInstalled(this, entry.name) || entry.installed;
            btnAdd.setVisibility(View.VISIBLE);
            cta.setText(R.string.cta_run);
            cta.setOnClickListener(v -> {
                // Запуск мини-приложения; установка на сервер — уникальная запись user_item.
                if (!entry.installed) {
                    CatalogApi.INSTANCE.install(this, entry.name, (ok, body) -> { });
                    entry.installed = true;
                }
                MiniAppRegistry.INSTANCE.open(this, entry.name);
            });
            if (installed) {
                btnAdd.setText(R.string.cta_added_to_mine_short);
                btnAdd.setEnabled(false);
                btnAdd.setAlpha(0.65f);
                btnAdd.setOnClickListener(null);
            } else {
                btnAdd.setText(R.string.cta_add_to_mine);
                btnAdd.setEnabled(true);
                btnAdd.setAlpha(1f);
                btnAdd.setOnClickListener(v -> {
                    MiniAppRegistry.INSTANCE.install(this, entry.name);
                    CatalogApi.INSTANCE.install(this, entry.name, (ok, body) -> { });
                    entry.installed = true;
                    Toast.makeText(this, R.string.detail_installed_ok, Toast.LENGTH_SHORT).show();
                    bindCta();
                });
            }
        } else {
            // Бот: основное действие — открыть чат; если ещё не добавлен — «Добавить».
            boolean added = entry.installed || BotFavorites.isFavorite(this, entry.name);
            btnAdd.setVisibility(View.GONE);
            if (added) {
                cta.setText(R.string.cta_open);
                cta.setOnClickListener(v -> openBotChat());
            } else {
                cta.setText(R.string.cta_add);
                cta.setOnClickListener(v -> {
                    if (!BotFavorites.isFavorite(this, entry.name)) {
                        BotFavorites.toggle(this, entry.name);
                        final String n = entry.name;
                        new Thread(() -> BotFavorites.setOnServer(this, n, true), "bot-fav-sync").start();
                    }
                    entry.installed = true;
                    bindCta();
                    openBotChat();
                });
            }
        }
        bindWidgetButton();
    }

    /**
     * Кнопка «Добавить виджет» под основной кнопкой «Запустить».
     * Показывается для самостоятельного виджета и для мини-приложения,
     * у которого в каталоге есть привязанный виджет.
     */
    private void bindWidgetButton() {
        // Виджеты отключены в базовой версии: кнопки добавления больше нет.
        btnWidget.setVisibility(View.GONE);
        btnWidget.setOnClickListener(null);
        if (true) return;
        String widgetId = null;
        if (isWidget()) {
            widgetId = entry.name;
        } else if (isMiniapp()) {
            WidgetRegistry.INSTANCE.loadCached(this);
            WidgetManifest w = WidgetRegistry.INSTANCE.widgetForMiniapp(entry.name);
            if (w != null) widgetId = w.getId();
            // Если каталог виджетов ещё не загружен — подтянем один раз и перерисуем кнопку.
            if (widgetId == null && WidgetRegistry.INSTANCE.getWidgets().isEmpty() && !widgetsRefreshRequested) {
                widgetsRefreshRequested = true;
                WidgetRegistry.INSTANCE.refresh(this, false, () -> {
                    ui.post(() -> {
                        if (!destroyed) bindCta();
                    });
                    return kotlin.Unit.INSTANCE;
                });
            }
        }
        if (TextUtils.isEmpty(widgetId)) return;

        final String id = widgetId;
        final boolean isApp = isMiniapp();
        boolean onHome = MiniAppWidgets.INSTANCE.isWidgetVisible(this, id);
        btnWidget.setVisibility(View.VISIBLE);
        btnWidget.setText(onHome ? R.string.cta_widget_remove : R.string.cta_widget_add);
        btnWidget.setOnClickListener(v -> {
            if (MiniAppWidgets.INSTANCE.isWidgetVisible(this, id)) {
                MiniAppWidgets.INSTANCE.removeWidget(this, id);
            } else {
                if (isApp) {
                    // Виджет мини-приложения имеет смысл только вместе с установленным приложением.
                    MiniAppRegistry.INSTANCE.install(this, entry.name);
                    if (!entry.installed) {
                        CatalogApi.INSTANCE.install(this, entry.name, (ok, body) -> { });
                        entry.installed = true;
                    }
                }
                MiniAppWidgets.INSTANCE.addWidget(this, id);
            }
            bindCta();
        });
    }

    private void openBotChat() {
        Intent i = new Intent(this, ChatKitChatActivity.class);
        i.putExtra(ChatKitChatActivity.EXTRA_PEER, entry.jid);
        startActivity(i);
    }

    private void bindRatingRow() {
        ratingRow.removeAllViews();
        int mine = entry.myRating > 0 ? (int) Math.round(entry.myRating) : 0;
        for (int star = 1; star <= 5; star++) {
            TextView tv = new TextView(this);
            tv.setText(star <= mine ? "★" : "☆");
            tv.setTextSize(26f);
            tv.setGravity(Gravity.CENTER);
            tv.setMinWidth(dp(48));
            tv.setMinHeight(dp(48));
            tv.setPadding(dp(4), dp(4), dp(4), dp(4));
            tv.setTextColor(getColor(star <= mine ? R.color.hg_primary : R.color.text_secondary));
            tv.setContentDescription(getString(R.string.bots_rating, String.valueOf(star)));
            tv.setClickable(true);
            tv.setFocusable(true);
            final int score = star;
            tv.setOnClickListener(v -> submitRating(score));
            ratingRow.addView(tv);
        }
    }

    private void submitRating(int score) {
        entry.myRating = score;
        bindRatingRow();
        CatalogApi.INSTANCE.setRating(this, entry.name, score, (ok, avg, count) -> {
            if (destroyed) return;
            if (ok) {
                if (avg > 0) entry.ratingAvg = avg;
                if (count > 0) entry.ratingCount = count;
                Toast.makeText(this, R.string.detail_rating_saved, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, R.string.detail_rating_failed, Toast.LENGTH_SHORT).show();
            }
            bindMetrics();
            bindRatingRow();
        });
    }

    private void bindReviews() {
        reviewsContainer.removeAllViews();
        List<CatalogApi.CatalogComment> comments = detail != null ? detail.comments : new ArrayList<>();
        int total = detail != null ? detail.commentsTotal : entry.commentsCount;
        reviewsLabel.setText(total > 0
                ? getString(R.string.detail_comments) + " · " + total
                : getString(R.string.detail_comments));

        if (loadingDetail && detail == null) {
            reviewsLoading.setText(R.string.detail_reviews_loading);
            reviewsLoading.setOnClickListener(null);
            reviewsLoading.setVisibility(View.VISIBLE);
            reviewsContainer.setVisibility(View.GONE);
            return;
        }
        if (detailFailed && detail == null) {
            reviewsLoading.setText(R.string.detail_load_failed);
            reviewsLoading.setOnClickListener(v -> loadDetail(true));
            reviewsLoading.setVisibility(View.VISIBLE);
            reviewsContainer.setVisibility(View.GONE);
            return;
        }
        reviewsLoading.setOnClickListener(null);
        reviewsLoading.setVisibility(View.GONE);
        reviewsContainer.setVisibility(View.VISIBLE);

        if (comments == null || comments.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.detail_no_reviews);
            empty.setTextColor(getColor(R.color.text_secondary));
            empty.setTextSize(14f);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(18), 0, dp(12));
            reviewsContainer.addView(empty);
            return;
        }
        for (CatalogApi.CatalogComment c : comments) {
            if (c == null || TextUtils.isEmpty(c.text)) continue;
            reviewsContainer.addView(reviewRow(c));
        }
    }

    private View reviewRow(CatalogApi.CatalogComment r) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackgroundResource(R.drawable.bg_card);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, 0, 0, dp(8));
        row.setLayoutParams(rowLp);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        String userName = TextUtils.isEmpty(r.userName) ? Str.get(R.string.user_placeholder) : r.userName;
        TextView author = new TextView(this);
        author.setText(userName);
        author.setTextColor(getColor(R.color.text_primary));
        author.setTextSize(14f);
        com.haligali.messenger.util.FontPrefs.applyStyle(author, Typeface.BOLD);
        author.setSingleLine(true);
        header.addView(author);

        if (r.rating >= 1 && r.rating <= 5) {
            TextView score = new TextView(this);
            score.setText("  ★ " + r.rating);
            score.setTextColor(getColor(R.color.hg_primary));
            score.setTextSize(13f);
            com.haligali.messenger.util.FontPrefs.applyStyle(score, Typeface.BOLD);
            header.addView(score);
        }

        String date = formatDate(r.createdAt);
        if (!date.isEmpty()) {
            TextView when = new TextView(this);
            when.setText("  ·  " + date);
            when.setTextColor(getColor(R.color.text_secondary));
            when.setTextSize(12f);
            when.setLayoutParams(new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            when.setGravity(Gravity.END);
            header.addView(when);
        }
        row.addView(header);

        TextView body = new TextView(this);
        body.setText(r.text.trim());
        body.setTextColor(getColor(R.color.text_primary));
        body.setTextSize(14f);
        body.setLineSpacing(dp(2), 1f);
        body.setPadding(0, dp(5), 0, 0);
        row.addView(body);
        return row;
    }

    // ---------------- dialogs / actions ----------------

    private void showReviewDialog() {
        EditText input = new EditText(this);
        input.setHint(R.string.detail_review_hint);
        input.setTextColor(getColor(R.color.text_primary));
        input.setHintTextColor(getColor(R.color.text_secondary));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(3);
        input.setMaxLines(6);
        input.setPadding(dp(16), dp(12), dp(16), dp(12));

        FrameLayout wrap = new FrameLayout(this);
        // Glass sheet for the review dialog: translucent surface + hairline rim.
        wrap.setBackgroundResource(R.drawable.bg_glass_sheet);
        wrap.setPadding(dp(8), dp(8), dp(8), dp(0));
        wrap.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.detail_write_review)
                .setView(wrap)
                .setPositiveButton(R.string.detail_send, (d, w) -> {
                    String text = input.getText() == null ? "" : input.getText().toString().trim();
                    if (text.isEmpty()) {
                        Toast.makeText(this, R.string.detail_review_failed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    sendReview(text);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void sendReview(String text) {
        if (sendingReview) return;
        sendingReview = true;
        int score = entry.myRating >= 1 && entry.myRating <= 5 ? (int) Math.round(entry.myRating) : 0;
        CatalogApi.INSTANCE.addComment(this, entry.name, text, score, (ok, body) -> {
            sendingReview = false;
            if (destroyed) return;
            if (ok) {
                // Сервер принимает отзыв в статус pending (пре-модерация),
                // поэтому честно сообщаем об отправке, а не о публикации.
                Toast.makeText(this, R.string.review_pending, Toast.LENGTH_SHORT).show();
                loadDetail(true);
            } else {
                Toast.makeText(this, R.string.detail_review_failed, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void showReportDialog() {
        final int[] chosen = { 0 };
        String[] labels = new String[REPORT_REASONS.length];
        for (int i = 0; i < labels.length; i++) labels[i] = getString(REPORT_LABELS[i]);
        AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.detail_report_title)
                .setSingleChoiceItems(labels, 0, (d, which) -> chosen[0] = which)
                .setPositiveButton(R.string.detail_send, (d, w) -> sendReport(REPORT_REASONS[chosen[0]]))
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void sendReport(String reason) {
        CatalogApi.INSTANCE.report(this, entry.name, reason, (ok, body) -> {
            if (destroyed) return;
            Toast.makeText(this,
                    ok ? R.string.detail_report_sent : R.string.detail_report_failed,
                    Toast.LENGTH_SHORT).show();
        });
    }

    private void shareItem() {
        try {
            if (entry == null) return;
            String name = displayName();
            if (name == null) name = "";
            String desc = !TextUtils.isEmpty(entry.description) ? entry.description.trim()
                    : (!TextUtils.isEmpty(entry.subtitle) ? entry.subtitle.trim() : "");
            // Не передаём пользовательский контент как format-args: '%' в имени/описании
            // ломает getString-форматирование и роняет экран.
            String text = name;
            if (!desc.isEmpty()) text += " — " + desc;
            text += " (Hydra)";
            String url = entry.url == null ? "" : entry.url.trim();
            if (!url.isEmpty()) text += "\n" + url;
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("text/plain");
            share.putExtra(Intent.EXTRA_TEXT, text);
            Intent chooser = Intent.createChooser(share, getString(R.string.detail_share));
            // Флаг на случай вызова из нестандартного контекста.
            if (!(this instanceof android.app.Activity)) {
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            startActivity(chooser);
        } catch (Throwable t) {
            DiagLog.w("CATALOG", "share miniapp link failed: " + t);
        }
    }

    // ---------------- formatting helpers ----------------

    private int countComments() {
        return detail != null && detail.comments != null ? detail.comments.size() : 0;
    }

    private int installsShown(BotsActivity.BotEntry b) {
        if (b.installsCount > 0) return b.installsCount;
        if (b.installs > 0) return b.installs;
        return b.users;
    }

    private static String formatRating(double avg) {
        return String.format(Locale.ROOT, "%.1f", avg);
    }

    private static String formatCount(int n) {
        return String.format(Locale.ROOT, "%,d", n).replace(',', ' ');
    }

    private static String formatDate(String iso) {
        if (iso == null) return "";
        String v = iso.trim();
        if (v.length() >= 10 && v.charAt(4) == '-' && v.charAt(7) == '-') {
            return v.substring(8, 10) + "." + v.substring(5, 7) + "." + v.substring(0, 4);
        }
        return v;
    }

    private static byte[] readAllBytes(InputStream in, int max) throws Exception {
        try (InputStream input = in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = input.read(buf)) >= 0) {
                total += n;
                if (total > max) throw new Exception("image too large");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
