package com.haligali.messenger.ui;

import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.miniapp.MiniAppCatalog;
import com.haligali.messenger.miniapp.MiniAppManifest;
import com.haligali.messenger.miniapp.MiniAppRegistry;

import java.util.ArrayList;
import java.util.List;

/**
 * Поиск по каталогу ботов и мини-приложений (фильтрация по загруженному кэшу каталога).
 * Результаты открывают детальную карточку ({@link CatalogDetailActivity}) или приложение.
 */
public class CatalogSearchActivity extends BaseActivity {
    private List<MiniAppManifest> results = new ArrayList<>();
    private SearchAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_catalog_search);

        findViewById(R.id.back).setOnClickListener(v -> finish());

        android.widget.EditText query = findViewById(R.id.query);
        findViewById(R.id.btnSearch).setOnClickListener(v -> runSearch(query.getText().toString()));
        query.setOnEditorActionListener((v, actionId, event) -> {
            runSearch(query.getText().toString());
            return true;
        });

        adapter = new SearchAdapter();
        ListView list = findViewById(R.id.list);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            MiniAppManifest m = results.get(position);
            MiniAppRegistry.INSTANCE.open(this, m.getId());
        });

        runSearch("");
    }

    private void runSearch(String q) {
        String ql = q.toLowerCase();
        List<MiniAppManifest> all = MiniAppCatalog.INSTANCE.loadCached(this);
        if (all == null || all.isEmpty()) all = MiniAppCatalog.INSTANCE.fallback();
        results.clear();
        for (MiniAppManifest m : all) {
            if (ql.isEmpty()
                    || (m.getTitle() != null && m.getTitle().toLowerCase().contains(ql))
                    || (m.getSubtitle() != null && m.getSubtitle().toLowerCase().contains(ql))
                    || containsAny(m.getTags(), ql)
                    || (m.getCategory() != null && m.getCategory().toLowerCase().contains(ql))) {
                results.add(m);
            }
        }
        adapter.notifyDataSetChanged();
        boolean empty = results.isEmpty();
        findViewById(R.id.empty).setVisibility(empty ? View.VISIBLE : View.GONE);
        findViewById(R.id.emptySub).setVisibility(empty ? View.VISIBLE : View.GONE);
        findViewById(R.id.list).setVisibility(empty ? View.GONE : View.VISIBLE);
    }

    private static boolean containsAny(List<String> tags, String ql) {
        if (tags == null) return false;
        for (String t : tags) if (t.toLowerCase().contains(ql)) return true;
        return false;
    }

    private class SearchAdapter extends BaseAdapter {
        @Override public int getCount() { return results.size(); }
        @Override public MiniAppManifest getItem(int p) { return results.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override public View getView(int p, View cv, ViewGroup parent) {
            if (cv == null) cv = LayoutInflater.from(CatalogSearchActivity.this)
                    .inflate(R.layout.item_bot_catalog, parent, false);
            MiniAppManifest m = getItem(p);
            TextView name = cv.findViewById(R.id.name);
            name.setText(m.getTitle());
            TextView desc = cv.findViewById(R.id.description);
            String subtitle = m.getSubtitle();
            desc.setText(TextUtils.isEmpty(subtitle) ? m.getCategory() : subtitle);
            TextView stats = cv.findViewById(R.id.stats);
            // В поиске показываем только юзернейм акцентом — как в каталоге.
            android.text.SpannableStringBuilder meta = new android.text.SpannableStringBuilder("@" + m.getId());
            meta.setSpan(new android.text.style.ForegroundColorSpan(
                    cv.getResources().getColor(R.color.hg_cat_link)),
                    0, meta.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            stats.setText(meta);
            stats.setVisibility(View.VISIBLE);
            ImageView actionIcon = cv.findViewById(R.id.actionIcon);
            boolean installed = MiniAppRegistry.INSTANCE.isInstalled(CatalogSearchActivity.this, m.getId());
            if (actionIcon != null) {
                actionIcon.setImageResource(installed ? R.drawable.ic_trash : R.drawable.ic_download);
                actionIcon.setColorFilter(installed
                        ? cv.getResources().getColor(R.color.hg_cat_text_muted)
                        : cv.getResources().getColor(R.color.hg_cat_link));
                actionIcon.setVisibility(View.VISIBLE);
            }
            return cv;
        }
    }
}
