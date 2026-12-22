package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.miniapp.MiniAppRatingStore;
import com.haligali.messenger.miniapp.MiniAppRegistry;

/**
 * Детальная карточка элемента каталога (бот или мини-приложение).
 * Получает {@link BotsActivity.BotEntry} через extra EXTRA_ENTRY.
 */
public class CatalogDetailActivity extends AppCompatActivity {
    public static final String EXTRA_ENTRY = "catalog_entry";

    private BotsActivity.BotEntry entry;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_catalog_detail);

        entry = (BotsActivity.BotEntry) getIntent().getSerializableExtra(EXTRA_ENTRY);
        if (entry == null) {
            finish();
            return;
        }

        findViewById(R.id.back).setOnClickListener(v -> finish());

        String name = entry.displayName.isEmpty() ? entry.name : entry.displayName;
        ((TextView) findViewById(R.id.title)).setText(name);

        // Подзаголовок: категория или пусто.
        ((TextView) findViewById(R.id.subtitle)).setText(subtitle());

        // Иконка: первая буква названия.
        TextView icon = findViewById(R.id.icon);
        icon.setText(name.substring(0, 1).toUpperCase());

        // Тип.
        boolean isMiniapp = "miniapp".equalsIgnoreCase(entry.type);
        TextView typeBadge = findViewById(R.id.typeBadge);
        typeBadge.setText(isMiniapp ? R.string.detail_type_miniapp : R.string.detail_type_bot);
        typeBadge.setBackgroundResource(isMiniapp ? R.drawable.tag_miniapp : R.drawable.tag_bot);

        // Бейджи полки.
        LinearLayout badgesRow = findViewById(R.id.badgesRow);
        badgesRow.removeAllViews();
        if (entry.badges != null) {
            LayoutInflater inflater = LayoutInflater.from(this);
            for (String badge : entry.badges) {
                if (TextUtils.isEmpty(badge)) continue;
                TextView chip = new TextView(this);
                chip.setText(badge);
                chip.setTextColor(0xFFFFFFFF);
                chip.setTextSize(11f);
                chip.setBackgroundResource(R.drawable.tag_miniapp);
                chip.setPadding(dp(6), dp(2), dp(6), dp(2));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.setMargins(0, 0, dp(8), 0);
                chip.setLayoutParams(lp);
                badgesRow.addView(chip);
            }
        }

        // Мета-строка: тип · владелец · установки · оценка.
        TextView meta = findViewById(R.id.meta);
        StringBuilder mb = new StringBuilder();
        mb.append(getString(isMiniapp ? R.string.detail_type_miniapp : R.string.detail_type_bot));
        if (!TextUtils.isEmpty(entry.owner)) mb.append(" · ").append(entry.owner);
        int installs = installsShown(entry);
        if (installs > 0) mb.append(" · ").append(getString(R.string.bots_stats_installs, installs));
        if (entry.ratingCount > 0 && entry.ratingAvg >= 0) {
            mb.append(" · ★ ").append(String.format("%.1f", entry.ratingAvg))
                    .append(" (").append(entry.ratingCount).append(")");
        }
        if (entry.trendRank > 0) {
            mb.append(" · ").append(getString(R.string.badge_trend_rank, entry.trendRank));
        }
        meta.setText(mb);

        // Рейтинг.
        TextView rating = findViewById(R.id.rating);
        if (entry.ratingCount > 0 && entry.ratingAvg >= 0) {
            rating.setText(String.format("★ %.1f (%d %s)", entry.ratingAvg, entry.ratingCount,
                    getResources().getQuantityString(R.plurals.bot_ratings_count, entry.ratingCount, entry.ratingCount)));
        } else {
            rating.setText(R.string.bot_no_ratings);
        }

        // Описание.
        TextView description = findViewById(R.id.description);
        String desc = !TextUtils.isEmpty(entry.description) ? entry.description :
                (!TextUtils.isEmpty(entry.about) ? entry.about : "");
        description.setText(TextUtils.isEmpty(desc) ? getString(R.string.bot_stats_empty) : desc);

        // CTA: Добавить / Открыть.
        Button cta = findViewById(R.id.cta);
        boolean installed = isMiniapp ? MiniAppRegistry.INSTANCE.isInstalled(this, entry.name) : entry.installed;
        cta.setText(installed ? R.string.cta_open : R.string.cta_add);
        cta.setOnClickListener(v -> {
            if (isMiniapp) {
                if (installed) {
                    MiniAppRegistry.INSTANCE.open(this, entry.name);
                } else {
                    MiniAppRegistry.INSTANCE.install(this, entry.name);
                    MiniAppRegistry.INSTANCE.open(this, entry.name);
                    Toast.makeText(this, R.string.bot_added, Toast.LENGTH_SHORT).show();
                }
            } else {
                Intent i = new Intent(this, ChatKitChatActivity.class);
                i.putExtra(ChatKitChatActivity.EXTRA_PEER, entry.jid);
                startActivity(i);
            }
        });

        // Поделиться.
        findViewById(R.id.btnShare).setOnClickListener(v -> {
            Intent share = new Intent(Intent.ACTION_SEND);
            share.setType("text/plain");
            share.putExtra(Intent.EXTRA_TEXT, name + " — " + desc + " (Hydra)");
            startActivity(Intent.createChooser(share, getString(R.string.detail_share)));
        });

        // Пожаловаться.
        findViewById(R.id.btnReport).setOnClickListener(v ->
                Toast.makeText(this, "Жалоба отправлена на модерацию", Toast.LENGTH_SHORT).show());

        // Отзывы: сначала локальный кэш, затем подтяжка с сервера.
        LinearLayout reviewsContainer = findViewById(R.id.reviewsContainer);
        bindReviews(reviewsContainer, MiniAppRatingStore.getReviews(this, entry.name));
        MiniAppRatingStore.fetchReviewsAsync(this, entry.name, serverReviews -> {
            // Сервер — источник достоверных отзывов: перерисовываем весь список.
            new Handler(Looper.getMainLooper()).post(() ->
                    bindReviews(reviewsContainer, serverReviews));
        });

        // Написать отзыв.
        findViewById(R.id.btnWriteReview).setOnClickListener(v -> {
            EditText input = new EditText(this);
            input.setHint("Ваш отзыв");
            input.setTextColor(getColor(R.color.text_primary));
            input.setHintTextColor(getColor(R.color.text_secondary));
            new AlertDialog.Builder(this)
                    .setTitle(R.string.detail_write_review)
                    .setView(input)
                    .setPositiveButton("Отправить", (d, w) -> {
                        String text = input.getText().toString().trim();
                        if (!text.isEmpty()) {
                            // Серверная запись с initData (идентификация пользователя).
                            MiniAppRatingStore.addReviewAsync(this, entry.name, text, 0, ok -> {
                                new Handler(Looper.getMainLooper()).post(() -> {
                                    Toast.makeText(CatalogDetailActivity.this,
                                            ok ? getString(R.string.review_added) : "Ошибка отправки отзыва",
                                            Toast.LENGTH_SHORT).show();
                                    // Обновим список: локально сразу, сервер — асинхронно.
                                    bindReviews(reviewsContainer, MiniAppRatingStore.getReviews(this, entry.name));
                                    MiniAppRatingStore.fetchReviewsAsync(this, entry.name,
                                            sr -> new Handler(Looper.getMainLooper()).post(
                                                    () -> bindReviews(reviewsContainer, sr)));
                                });
                            });
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        });
    }

    private void bindReviews(LinearLayout container, java.util.List<MiniAppRatingStore.Review> reviews) {
        container.removeAllViews();
        if (reviews.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.detail_no_reviews);
            empty.setTextColor(getColor(R.color.text_secondary));
            empty.setTextSize(14f);
            container.addView(empty);
            return;
        }
        for (MiniAppRatingStore.Review r : reviews) {
            container.addView(reviewRow(r));
        }
    }

    private View reviewRow(MiniAppRatingStore.Review r) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, 6, 0, 10);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        TextView author = new TextView(this);
        String userName = r.getUserName();
        author.setText(TextUtils.isEmpty(userName) ? "Пользователь" : userName);
        author.setTextColor(getColor(R.color.text_primary));
        author.setTextSize(13f);
        author.setTypeface(null, android.graphics.Typeface.BOLD);
        TextView score = new TextView(this);
        score.setText("  ★ " + r.getRating());
        score.setTextColor(getColor(R.color.hg_primary));
        score.setTextSize(13f);
        header.addView(author);
        header.addView(score);
        row.addView(header);

        TextView body = new TextView(this);
        body.setText(r.getText());
        body.setTextColor(getColor(R.color.text_primary));
        body.setTextSize(14f);
        row.addView(body);
        return row;
    }

    private String subtitle() {
        if (!TextUtils.isEmpty(entry.subtitle)) return entry.subtitle;
        if (!TextUtils.isEmpty(entry.category)) return entry.category;
        return "";
    }

    private int installsShown(BotsActivity.BotEntry b) {
        if (b.installsCount > 0) return b.installsCount;
        if (b.installs > 0) return b.installs;
        return b.users;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

}
