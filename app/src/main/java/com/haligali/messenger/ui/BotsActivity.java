package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.miniapp.CatalogApi;
import com.haligali.messenger.miniapp.MiniAppCatalog;
import com.haligali.messenger.miniapp.MiniAppManifest;
import com.haligali.messenger.miniapp.MiniAppRegistry;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.BotFavorites;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.RequestGate;
import com.haligali.messenger.util.SearchTokens;
import com.haligali.messenger.util.Usernames;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.Serializable;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Base64;
import java.util.Locale;
import java.util.Set;

/** Bots island tab: my bots first, then the global catalog (BotFather pinned). */
public class BotsActivity extends androidx.appcompat.app.AppCompatActivity {
    private static final String[] CATALOG_URLS = {
            "https://hydrachat.online/bots/catalog.json",
            "https://panel.hydrachat.online/api/public/bots"
    };
    private static final int TYPE_HEADER = 0;
    private static final int TYPE_BOT = 1;

    // Полки над лентой.
    private static final int SHELF_ALL = 0;
    private static final int SHELF_RECOMMENDED = 1;
    private static final int SHELF_POPULAR = 2;
    private static final int SHELF_NEW = 3;
    private static final int SHELF_TRENDING = 4;

    // Вкладки каталога.
    private static final int TAB_APPS = 0;
    private static final int TAB_BOTS = 1;
    private int currentTab = TAB_APPS;

    // Режимы сортировки основной ленты.
    private static final int SORT_DEFAULT = 0;
    private static final int SORT_POPULAR = 1;
    private static final int SORT_RATING = 2;
    private static final int SORT_NEW = 3;

    private EditText search;
    private View clearBtn;
    private TextView btnFilters;
    private HorizontalScrollView shelvesScroll;
    private LinearLayout shelvesBar;
    private ProgressBar progress;
    private Button retry;
    private TextView status;
    private View skeleton;
    private ScrollView catalogScroll;
    private LinearLayout listContainer;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<BotEntry> all = new ArrayList<>();
    private final List<Object> rows = new ArrayList<>();
    private boolean loadFailed;
    private boolean initialLoad = true;
    private Set<String> favCache = new HashSet<>();
    private Set<String> chatCache = new HashSet<>();
    private String ownCache = null;

    // Активная полка.
    private int currentShelf = SHELF_ALL;
    // Фильтры (диалог "Фильтры").
    private String filterType = "";          // "", "bot", "miniapp"
    private String filterCategory = "";      // пусто = все категории
    private double filterRatingMin = -1;     // -1 = без ограничения
    private int filterSort = SORT_DEFAULT;   // режим сортировки ленты
    private boolean filterRecommendedOnly;
    private boolean filterInstalledOnly;

    public static final class BotEntry implements Serializable {
        private static final long serialVersionUID = 1L;

        public String name = "";
        public String jid = "";
        public String displayName = "";
        public String owner = "";
        public String subtitle = "";        // подзаголовок элемента (из манифеста/каталога)
        public String category = "";         // категория элемента (для полок/фильтров)
        public boolean system;
        public boolean featured;
        public String type = "bot";          // "bot" | "miniapp"
        public String photoUrl = "";         // URL логотипа (для miniapp)
        public String url = "";              // веб-адрес mini-app (для «Поделиться»)
        public final List<String> badges = new ArrayList<>(); // ярлыки карточки
        public final List<String> screenshots = new ArrayList<>(); // скриншоты для детальной страницы
        // Fail-closed: private unless explicitly published (or a true
        // system bot — see systemBot()). A missing "public" key in some
        // snapshot must never surface a bot to everyone.
        public boolean pub = false;
        public final List<String> tags = new ArrayList<>();
        public String description = "";
        public String about = "";
        public final List<String> commands = new ArrayList<>();
        public String created = "";
        public int users;
        public int installs;
        public int installsCount;            // viewer-facing установки (stats.installs_count)
        public int trendRank;                // позиция в тренде (0 = не в тренде)
        public int messagesSent;
        public int updates;
        public int commentsCount;
        public String lastActiveAt = "";
        public double ratingAvg = -1;
        public double ratingRawAvg = -1;
        public int ratingCount;
        public int score;
        // Состояние элемента relative к текущему пользователю (viewer_state).
        public boolean installed;            // viewer.installed
        public double myRating = -1;         // viewer.my_rating

        public boolean isMine(@Nullable String ownBare) {
            return ownBare != null && owner != null && ownBare.equalsIgnoreCase(owner);
        }

        @NonNull public String commandsText() {
            return String.join("\n", commands);
        }

        @NonNull public Intent profileIntent(@NonNull android.content.Context ctx) {
            Intent i = new Intent(ctx, BotProfileActivity.class);
            i.putExtra(BotProfileActivity.EXTRA_NAME, name);
            i.putExtra(BotProfileActivity.EXTRA_JID, jid);
            i.putExtra(BotProfileActivity.EXTRA_DISPLAY_NAME, displayName);
            i.putExtra(BotProfileActivity.EXTRA_OWNER, owner == null ? "" : owner);
            i.putExtra(BotProfileActivity.EXTRA_SYSTEM, system);
            i.putExtra(BotProfileActivity.EXTRA_DESCRIPTION, description == null ? "" : description);
            i.putExtra(BotProfileActivity.EXTRA_ABOUT, about == null ? "" : about);
            i.putExtra(BotProfileActivity.EXTRA_COMMANDS, commandsText());
            i.putExtra(BotProfileActivity.EXTRA_CREATED, created == null ? "" : created);
            i.putExtra(BotProfileActivity.EXTRA_USERS, installs > 0 ? installs : users);
            i.putExtra(BotProfileActivity.EXTRA_MESSAGES, messagesSent);
            i.putExtra(BotProfileActivity.EXTRA_UPDATES, updates);
            i.putExtra(BotProfileActivity.EXTRA_LAST_ACTIVE, lastActiveAt == null ? "" : lastActiveAt);
            i.putExtra(BotProfileActivity.EXTRA_RATING_AVG, ratingAvg);
            i.putExtra(BotProfileActivity.EXTRA_RATING_RAW_AVG, ratingRawAvg);
            i.putExtra(BotProfileActivity.EXTRA_RATING_COUNT, ratingCount);
            i.putExtra(BotProfileActivity.EXTRA_SCORE, score);
            i.putExtra(BotProfileActivity.EXTRA_TAGS, String.join(", ", tags));
            i.putExtra(BotProfileActivity.EXTRA_PUBLIC, pub);
            return i;
        }
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.refreshCatalogForce(this);
        } catch (Throwable t) {
            android.util.Log.w("BotsActivity", "miniapp catalog refresh failed", t);
        }
        setContentView(R.layout.activity_bots);

        search = findViewById(R.id.search);
        clearBtn = findViewById(R.id.clear);
        btnFilters = findViewById(R.id.btnFilters);
        shelvesScroll = findViewById(R.id.shelvesScroll);
        shelvesBar = findViewById(R.id.shelvesBar);
        progress = findViewById(R.id.progress);
        retry = findViewById(R.id.retry);
        status = findViewById(R.id.status);
        skeleton = findViewById(R.id.skeleton);
        catalogScroll = findViewById(R.id.catalogScroll);
        listContainer = findViewById(R.id.list);
        findViewById(R.id.back).setOnClickListener(v -> BottomIsland.finishWithTransition(this));
        View myMiniApps = findViewById(R.id.myMiniApps);
        if (myMiniApps != null) myMiniApps.setOnClickListener(v ->
                startActivity(new Intent(this, MyMiniAppsActivity.class)));
        View btnRefresh = findViewById(R.id.btnRefresh);
        if (btnRefresh != null) btnRefresh.setOnClickListener(v -> refreshCatalog());
        if (btnFilters != null) btnFilters.setOnClickListener(v -> openFilters());

        // Вкладки: "Приложения" / "Боты".
        View tabApps = findViewById(R.id.tab_apps);
        View tabBots = findViewById(R.id.tab_bots);
        View.OnClickListener tabClick = v -> {
            int next = (v != null && v.getId() == R.id.tab_bots) ? TAB_BOTS : TAB_APPS;
            if (currentTab == next) return;
            currentTab = next;
            refreshTabs();
            applyFilter(search.getText() == null ? "" : search.getText().toString());
            scrollToTop();
        };
        if (tabApps != null) tabApps.setOnClickListener(tabClick);
        if (tabBots != null) tabBots.setOnClickListener(tabClick);
        refreshTabs();

        // Полки: "Рекомендуемое" / "Популярное" / "Набирающие популярность" / "Новое" (+ вся лента).
        int[] shelfIds = {
                R.id.shelf_all, R.id.shelf_recommended, R.id.shelf_popular, R.id.shelf_trending, R.id.shelf_new
        };
        int[] shelfModes = {
                SHELF_ALL, SHELF_RECOMMENDED, SHELF_POPULAR, SHELF_TRENDING, SHELF_NEW
        };
        for (int i = 0; i < shelfIds.length; i++) {
            View chip = findViewById(shelfIds[i]);
            if (chip == null) continue;
            final int mode = shelfModes[i];
            chip.setOnClickListener(v -> {
                if (currentShelf == mode) return;
                currentShelf = mode;
                refreshShelfChips();
                applyFilter(search.getText() == null ? "" : search.getText().toString());
                scrollToTop();
            });
        }
        refreshShelfChips();

        if (clearBtn != null) clearBtn.setOnClickListener(v -> {
            search.setText("");
            search.requestFocus();
        });
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                updateClear(s);
                applyFilter(s == null ? "" : s.toString());
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        retry.setOnClickListener(v -> refreshCatalog());
        updateFilterButton();
        BottomIsland.attach(this, BottomIsland.TAB_BOTS);
        refreshCatalog();
    }

    /** Ручное обновление ленты (кнопка в шапке / «Повторить»): skeleton + перезагрузка. */
    private void refreshCatalog() {
        if (retry != null) retry.setVisibility(View.GONE);
        hideStatus();
        if (skeleton != null) skeleton.setVisibility(View.VISIBLE);
        if (progress != null) progress.setVisibility(View.VISIBLE);
        loadFailed = false;
        loadCatalog();
    }

    @Override protected void onResume() {
        super.onResume();
        try { BottomIsland.updateBadges(this); } catch (Throwable ignored) {}
        applyFilter(search.getText() == null ? "" : search.getText().toString());
    }

    private void updateClear(CharSequence s) {
        if (clearBtn == null) return;
        clearBtn.setVisibility((s != null && s.length() > 0) ? View.VISIBLE : View.GONE);
    }

    private void refreshTabs() {
        TextView apps = findViewById(R.id.tab_apps);
        TextView bots = findViewById(R.id.tab_bots);
        if (apps != null) {
            boolean active = currentTab == TAB_APPS;
            apps.setTextColor(active ? getColor(R.color.white) : getColor(R.color.text_secondary));
            apps.setBackgroundResource(active ? R.drawable.bg_catalog_tab_active : android.R.color.transparent);
        }
        if (bots != null) {
            boolean active = currentTab == TAB_BOTS;
            bots.setTextColor(active ? getColor(R.color.white) : getColor(R.color.text_secondary));
            bots.setBackgroundResource(active ? R.drawable.bg_catalog_tab_active : android.R.color.transparent);
        }
    }

    private void scrollToTop() {
        if (catalogScroll == null) return;
        catalogScroll.post(() -> {
            if (catalogScroll != null) catalogScroll.scrollTo(0, 0);
        });
    }

    private void refreshShelfChips() {
        int[] ids = { R.id.shelf_all, R.id.shelf_recommended, R.id.shelf_popular, R.id.shelf_trending, R.id.shelf_new };
        for (int id : ids) {
            TextView chip = findViewById(id);
            if (chip == null) continue;
            boolean active;
            if (id == R.id.shelf_all) active = currentShelf == SHELF_ALL;
            else if (id == R.id.shelf_recommended) active = currentShelf == SHELF_RECOMMENDED;
            else if (id == R.id.shelf_popular) active = currentShelf == SHELF_POPULAR;
            else if (id == R.id.shelf_trending) active = currentShelf == SHELF_TRENDING;
            else active = currentShelf == SHELF_NEW;
            chip.setTextColor(active ? getColor(R.color.hg_primary) : getColor(R.color.text_secondary));
            chip.setBackgroundResource(active ? R.drawable.bg_shelf_chip_active : R.drawable.bg_shelf_chip);
        }
    }

    private String shelfTitle() {
        int res;
        if (currentShelf == SHELF_RECOMMENDED) res = R.string.shelf_recommended;
        else if (currentShelf == SHELF_POPULAR) res = R.string.shelf_popular;
        else if (currentShelf == SHELF_TRENDING) res = R.string.shelf_trending;
        else if (currentShelf == SHELF_NEW) res = R.string.shelf_new;
        else res = R.string.shelf_all;
        return getString(R.string.shelf_title, getString(res));
    }

    private void loadCatalog() {
        progress.setVisibility(View.VISIBLE);
        hideStatus();
        retry.setVisibility(View.GONE);
        new Thread(() -> {
            List<BotEntry> res = null;
            for (String url : CATALOG_URLS) {
                // The panel caps requests per IP, and the same catalog is
                // fetched by search and the channel list: take one of the
                // device-wide slots before opening a connection.
                if (!RequestGate.PANEL.acquire(3000)) {
                    DiagLog.w("BOTS", "catalog fetch deferred, device request limit reached");
                    continue;
                }
                try {
                    String text = fetchText(url, 512 * 1024);
                    res = parseCatalog(text);
                    if (res != null && !res.isEmpty()) break;
                } catch (Throwable t) {
                    DiagLog.w("BOTS", "catalog source failed " + url + ": " + t);
                } finally {
                    RequestGate.PANEL.release();
                }
            }
            List<CatalogApi.CatalogItem> serverCatalog = null;
            try {
                serverCatalog = CatalogApi.INSTANCE.fetchAllSync(BotsActivity.this, 100);
            } catch (Throwable t) {
                DiagLog.w("BOTS", "server catalog fetch failed: " + t);
            }
            final boolean serverOk = serverCatalog != null && !serverCatalog.isEmpty();
            final boolean failed = (res == null || res.isEmpty()) && !serverOk;
            final List<BotEntry> result = (res == null || res.isEmpty()) ? fallbackBots() : res;
            if (serverOk) mergeServerCatalog(result, serverCatalog);
            if (!failed) ensureSystemBots(result);
            mergeMyBots(result);
            try { BotFavorites.fetchFromServer(BotsActivity.this); }
            catch (Throwable ignored) {}
            ui.post(() -> {
                progress.setVisibility(View.GONE);
                skeleton.setVisibility(View.GONE);
                loadFailed = failed;
                initialLoad = false;
                all.clear();
                all.addAll(result);
                applyFilter(search.getText() == null ? "" : search.getText().toString());
                if (failed) {
                    status.setText(getString(R.string.bots_load_failed));
                    status.setVisibility(View.VISIBLE);
                    retry.setVisibility(View.VISIBLE);
                }
                // Pull vCard photos for catalog rows (cached locally afterwards).
                try {
                    for (BotEntry b : result) {
                        if (b != null && b.jid != null && !b.jid.isEmpty()) {
                            XmppManager.get(this).fetchAvatar(b.jid);
                        }
                    }
                } catch (Throwable ignored) {}
            });
        }, "bots-catalog-load").start();
    }

    /** Merge the caller's own bots (incl. unpublished) over the public catalog. */
    private void mergeMyBots(List<BotEntry> result) {
        try {
            String text = fetchTextAuthed("https://panel.hydrachat.online/api/me/bots");
            if (text == null) return;
            List<BotEntry> mine = parseCatalog(text);
            if (mine == null) return;
            Set<String> have = new HashSet<>();
            for (BotEntry b : result) have.add(normName(b.name));
            for (BotEntry b : mine) {
                if (b != null && !have.contains(normName(b.name))) result.add(b);
            }
        } catch (Throwable t) {
            DiagLog.w("BOTS", "me bots merge failed: " + t);
        }
    }

    /** Слияние серверного каталога `/api/v1/catalog` (полные описания, скриншоты,
     *  рейтинги, отзывы, состояние viewer) с локальным фолбэком mini-app. */
    private static void mergeServerCatalog(List<BotEntry> result, List<CatalogApi.CatalogItem> serverItems) {
        if (result == null || serverItems == null) return;
        for (CatalogApi.CatalogItem it : serverItems) {
            if (it == null || it.id == null || it.id.trim().isEmpty()) continue;
            String id = normName(it.id);
            java.util.Iterator<BotEntry> iter = result.iterator();
            while (iter.hasNext()) {
                BotEntry cur = iter.next();
                if (cur != null && "miniapp".equalsIgnoreCase(cur.type) && normName(cur.name).equals(id)) {
                    iter.remove();
                }
            }
            result.add(fromCatalogItem(it));
        }
    }

    static BotEntry fromCatalogItem(CatalogApi.CatalogItem it) {
        BotEntry e = new BotEntry();
        e.name = normName(it.id);
        e.jid = e.name + "@localhost";
        e.displayName = it.title == null || it.title.trim().isEmpty() ? e.name : it.title.trim();
        e.type = "bot".equalsIgnoreCase(it.type) ? "bot" : "miniapp";
        e.owner = it.owner == null ? "" : it.owner;
        e.system = false;
        e.pub = true;
        e.featured = it.isFeatured || it.isRecommended || it.badges.contains("recommended");
        e.photoUrl = it.photo == null ? "" : it.photo;
        e.url = it.url == null ? "" : it.url;
        e.category = it.category == null ? "" : it.category;
        e.subtitle = it.subtitle == null ? "" : it.subtitle;
        e.description = it.description == null || it.description.trim().isEmpty()
                ? e.subtitle : it.description;
        e.about = e.description;
        e.badges.addAll(it.badges);
        if (it.isRecommended && !e.badges.contains("recommended")) e.badges.add("recommended");
        e.tags.addAll(it.tags);
        e.screenshots.addAll(it.screenshots);
        e.installs = it.installsCount;
        e.installsCount = it.installsCount;
        e.users = it.usersCount;
        e.ratingAvg = it.ratingCount > 0 ? it.ratingAvg : -1;
        e.ratingCount = it.ratingCount;
        e.commentsCount = it.commentsCount;
        e.installed = it.installed;
        e.myRating = it.myRating > 0 ? it.myRating : -1;
        return e;
    }

    /** Слияние серверного каталога и запасного списка mini-app. */
    private static boolean alreadyHasMiniapp(List<BotEntry> result, String id) {
        for (BotEntry e : result) {
            if (e != null && "miniapp".equalsIgnoreCase(e.type)
                    && normName(e.name).equals(normName(id))) return true;
        }
        return false;
    }

    private String fetchTextAuthed(String url) throws Exception {
        String user = null;
        String pw = null;
        try {
            XmppManager xm = XmppManager.get(this);
            user = xm.ownLocalpart();
            pw = xm.savedPassword();
        } catch (Throwable ignored) {}
        if (user == null || user.isEmpty() || pw == null || pw.isEmpty()) return null;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Accept", "application/json");
        String basic = Base64.getEncoder().encodeToString(
                (user + ":" + pw).getBytes("UTF-8"));
        conn.setRequestProperty("Authorization", "Basic " + basic);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            return null;
        }
        try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (out.size() + n > 512 * 1024) throw new Exception("too large");
                out.write(buf, 0, n);
            }
            return out.toString("UTF-8");
        } finally {
            conn.disconnect();
        }
    }

    /** The official system bots, always present even if catalogs fail. */
    private List<BotEntry> fallbackBots() {
        List<BotEntry> out = new ArrayList<>();
        out.add(systemBot("botfather", "BotFather",
                getString(R.string.botfather_fallback_desc), getString(R.string.botfather_fallback_desc), 30));
        out.add(systemBot("hgmonitor_bot", getString(R.string.bot_hgmonitor_name),
                getString(R.string.bot_hgmonitor_desc), getString(R.string.bot_hgmonitor_about), 29));
        out.add(systemBot("support", getString(R.string.bot_support_name),
                getString(R.string.bot_support_desc), getString(R.string.bot_support_about), 28));

        // Мини-приложения из каталога (web mini-apps) показываем в общем каталоге.
        try {
            java.util.List<MiniAppManifest> catalog =
                    MiniAppCatalog.INSTANCE.loadCached(this);
            if (catalog == null || catalog.isEmpty()) {
                catalog = MiniAppCatalog.INSTANCE.fallback();
            }
            int rank = 27;
            for (MiniAppManifest m : catalog) {
                if (m == null) continue;
                String id = m.getId();
                if (id == null || id.trim().isEmpty()) continue;
                // не дублируем уже добавленных ботов
                boolean exists = false;
                for (BotEntry e : out) { if (id.equals(e.name)) { exists = true; break; } }
                if (exists) continue;
                if (!"web".equalsIgnoreCase(m.getType())) continue;
                String title = (m.getTitle() == null || m.getTitle().trim().isEmpty()) ? id : m.getTitle();
                String sub = m.getSubtitle() == null ? "" : m.getSubtitle();
                BotEntry e = systemBot(id, title, sub, sub, rank--);
                e.type = "miniapp";
                e.photoUrl = m.getPhoto() == null ? "" : m.getPhoto();
                e.url = m.getUrl() == null ? "" : m.getUrl();
                e.category = m.getCategory();
                e.tags.add("app");
                e.tags.addAll(m.getTags());
                e.badges.addAll(m.getBadges());
                if (m.getRecommended() && !e.badges.contains("recommended")) e.badges.add("recommended");
                e.screenshots.addAll(m.getScreenshots());
                e.description = sub;
                e.installs = m.getInstalls();
                e.installsCount = m.getInstalls();
                e.users = m.getUsers();
                e.ratingAvg = m.getRatingAvg();
                e.ratingCount = m.getRatingCount();
                e.commentsCount = 0;
                e.featured = m.getFeatured() || m.getRecommended();
                e.installed = MiniAppRegistry.INSTANCE.isInstalled(this, id);
                out.add(e);
            }
        } catch (Throwable t) {
            // fallback: хотя бы валюту
            BotEntry currency = systemBot("currency_app", "Курс валют",
                    "Актуальный курс валют", "Мини-приложение: курс валют", 26);
            currency.type = "miniapp";
            currency.tags.add("app");
            currency.description = "Мини-приложение: актуальный курс валют";
            fillMiniAppStats(currency, "currency_app");
            out.add(currency);
        }
        return out;
    }

    /** Заполняет статистику mini app из MiniAppCatalog. */
    private void fillMiniAppStats(BotEntry b, String appId) {
        try {
            java.util.List<MiniAppManifest> catalog =
                    MiniAppCatalog.INSTANCE.loadCached(this);
            if (catalog == null) catalog = MiniAppCatalog.INSTANCE.fallback();
            for (MiniAppManifest m : catalog) {
                if (m != null && appId.equals(m.getId())) {
                    b.installs = m.getInstalls();
                    b.users = m.getUsers();
                    b.ratingAvg = m.getRatingAvg();
                    b.ratingCount = m.getRatingCount();
                    break;
                }
            }
        } catch (Throwable ignored) {}
    }

    private BotEntry systemBot(String name, String displayName, String desc, String about, int score) {
        BotEntry b = new BotEntry();
        b.name = name;
        b.jid = name + "@localhost";
        b.displayName = displayName;
        b.owner = "system";
        b.system = true;
        b.featured = true;
        b.pub = true;
        b.description = desc;
        b.about = about;
        b.commands.add(getString(R.string.bot_commands_hint));
        b.score = score;
        return b;
    }

    /** Guarantee the two system bots exist in a loaded catalog. */
    private void ensureSystemBots(List<BotEntry> list) {
        for (BotEntry sys : fallbackBots()) {
            boolean present = false;
            for (BotEntry b : list) {
                if (sys.name.equals(b.name)) { present = true; break; }
            }
            if (!present) list.add(sys);
        }
    }

    /** Bundled avatar for system bots (used when no vCard photo is cached). */
    static int systemBotAvatarRes(String name) {
        return AvatarStore.systemBotAvatarRes(name == null ? "" : name + "@localhost");
    }

    private static int systemBotRank(String name) {
        if ("botfather".equals(name)) return 0;
        if ("hgmonitor_bot".equals(name)) return 1;
        if ("support".equals(name)) return 2;
        return 100;
    }

    private static List<BotEntry> parseCatalog(String text) throws Exception {
        JSONObject root = new JSONObject(text);
        JSONArray arr = root.optJSONArray("bots");
        if (arr == null) return null;
        List<BotEntry> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            BotEntry b = new BotEntry();
            b.name = o.optString("name", "").trim().toLowerCase(Locale.ROOT);
            if (b.name.isEmpty()) continue;
            // Decommissioned: TokenBot's commands live in BotFather now; never
            // surface it even if an older/static catalog still lists it.
            if ("tokenbot".equals(b.name)) continue;
            b.jid = o.optString("jid", b.name + "@localhost");
            b.displayName = o.optString("displayName", b.name);
            if (b.displayName.isEmpty()) b.displayName = b.name;
            b.owner = o.optString("owner", "");
            b.category = o.optString("category", "");
            b.system = o.optBoolean("system", false);
            b.featured = o.optBoolean("featured", false);
            b.type = o.optString("type", "bot");
            if (!"bot".equals(b.type) && !"miniapp".equals(b.type)) b.type = "bot";
            b.description = o.optString("description", "");
            b.about = o.optString("about", "");
            b.subtitle = o.optString("subtitle", "");
            b.created = o.optString("created", "");
            JSONArray commands = o.optJSONArray("commands");
            if (commands != null) {
                for (int c = 0; c < commands.length(); c++) {
                    JSONObject cmd = commands.optJSONObject(c);
                    if (cmd == null) continue;
                    String name = cmd.optString("command", "").trim();
                    String desc = cmd.optString("description", "").trim();
                    if (!name.isEmpty()) b.commands.add("/" + name + (desc.isEmpty() ? "" : " " + desc));
                }
            }
            // Fail-closed default: missing key = private (matches server).
            b.pub = o.optBoolean("public", false);
            JSONArray tagsArr = o.optJSONArray("tags");
            if (tagsArr != null) {
                for (int t = 0; t < tagsArr.length(); t++) {
                    String tag = SearchTokens.normTag(
                            tagsArr.optString(t, ""));
                    if (!tag.isEmpty() && !b.tags.contains(tag)
                            && b.tags.size() < SearchTokens.MAX_TAGS) {
                        b.tags.add(tag);
                    }
                }
            }
            JSONArray badgesArr = o.optJSONArray("badges");
            if (badgesArr != null) {
                for (int t = 0; t < badgesArr.length(); t++) {
                    String tag = badgesArr.optString(t, "").trim();
                    if (!tag.isEmpty() && !b.badges.contains(tag)) b.badges.add(tag);
                }
            }
            JSONArray shotsArr = o.optJSONArray("screenshots");
            if (shotsArr != null) {
                for (int t = 0; t < shotsArr.length(); t++) {
                    String url = shotsArr.optString(t, "").trim();
                    if (!url.isEmpty()) b.screenshots.add(url);
                }
            }
            JSONObject stats = o.optJSONObject("stats");
            if (stats != null) {
                b.users = stats.optInt("users", 0);
                // installs = distinct non-owner users (generated catalog);
                // falls back to the legacy users counter on old snapshots.
                b.installs = stats.has("installs") ? stats.optInt("installs", 0) : b.users;
                b.installsCount = stats.optInt("installs_count", 0);
                b.trendRank = stats.optInt("trend_rank", o.optInt("trend_rank", 0));
                b.messagesSent = stats.optInt("messagesSent", 0);
                b.updates = stats.optInt("updates", 0);
                b.lastActiveAt = stats.optString("lastActiveAt", "");
                b.commentsCount = stats.optInt("comments_count", 0);
            }
            JSONObject viewer = o.optJSONObject("viewer");
            if (viewer != null) {
                b.installed = viewer.optBoolean("installed", false);
                b.myRating = viewer.isNull("my_rating") ? -1 : viewer.optDouble("my_rating", -1);
            }
            JSONObject rating = o.optJSONObject("rating");
            if (rating != null) {
                b.ratingAvg = rating.isNull("avg") ? -1 : rating.optDouble("avg", -1);
                b.ratingRawAvg = rating.isNull("raw_avg") ? -1 : rating.optDouble("raw_avg", -1);
                b.ratingCount = rating.optInt("count", 0);
                b.score = rating.optInt("score", 0);
            }
            out.add(b);
        }
        return out;
    }

    /** pure sectioning for the bots list (unit-tested): created > favorite > system > chatting(shelf) > catalog. */
    public static final class Sections {
        public final List<BotEntry> created = new ArrayList<>();
        public final List<BotEntry> shelf = new ArrayList<>();
        public final List<BotEntry> system = new ArrayList<>();
        public final List<BotEntry> catalog = new ArrayList<>();
    }

    static String normName(String n) {
        if (n == null) return "";
        String v = n.trim().toLowerCase(Locale.ROOT);
        int at = v.indexOf('@');
        return at >= 0 ? v.substring(0, at) : v;
    }

    static String normJid(String j) {
        return j == null ? "" : j.trim().toLowerCase(Locale.ROOT);
    }

    @NonNull public static Sections partition(@NonNull List<BotEntry> all, @NonNull String own,
                                       @Nullable Set<String> favorites, @Nullable Set<String> chattingJids) {
        Sections s = new Sections();
        for (BotEntry b : all) {
            if (b == null) continue;
            // Private bots are visible only to their owner — never leak them
            // into shelf/system/catalog for other accounts, whatever source
            // (generated catalog, stale snapshot, merged lists) delivered them.
            if (!b.pub && !b.isMine(own)) continue;
            if (b.isMine(own)) s.created.add(b);
            else if (favorites != null && favorites.contains(normName(b.name))) s.shelf.add(b);
            else if (b.system) s.system.add(b);
            else if (chattingJids != null && chattingJids.contains(normJid(b.jid))) s.shelf.add(b);
            else s.catalog.add(b);
        }
        return s;
    }

    /** Распространяется ли элемент на выбранную полку. */
    private boolean shelfMatch(BotEntry b) {
        if (b == null) return false;
        switch (currentShelf) {
            case SHELF_RECOMMENDED:
                // Полка и фильтр «Рекомендуемые» — только явно рекомендованные
                // (is_recommended / бейдж "recommended"). «Редакция» (featured)
                // остаётся отдельным бейджем и не должна подмешиваться сюда.
                return b.badges.contains("recommended");
            case SHELF_POPULAR:
            case SHELF_TRENDING:
            case SHELF_NEW:
                return true; // полка задаёт сортировку всего пула
            default:
                return true;
        }
    }

    private boolean typeMatch(BotEntry b) {
        // Вкладка каталога задаёт базовый тип.
        String want = (filterType != null && !filterType.isEmpty())
                ? filterType
                : (currentTab == TAB_BOTS ? "bot" : "miniapp");
        return want.equalsIgnoreCase(b.type);
    }

    private boolean categoryMatch(BotEntry b) {
        if (filterCategory == null || filterCategory.isEmpty()) return true;
        return b.category != null && b.category.equalsIgnoreCase(filterCategory)
                || b.badges.contains(filterCategory);
    }

    private boolean ratingMatch(BotEntry b) {
        if (filterRatingMin <= 0) return true;
        return b.ratingCount > 0 && b.ratingAvg >= filterRatingMin;
    }

    private boolean recommendedItem(BotEntry b) {
        return b != null && b.badges != null && b.badges.contains("recommended");
    }

    private boolean itemInstalled(BotEntry b) {
        if ("miniapp".equalsIgnoreCase(b.type)) {
            return MiniAppRegistry.INSTANCE.isInstalled(this, b.name);
        }
        return b.installed || b.isMine(ownCache) || favCache.contains(normName(b.name));
    }

    private int installsShown(BotEntry b) {
        if (b.installsCount > 0) return b.installsCount;
        if (b.installs > 0) return b.installs;
        return b.users;
    }

    private void openItem(BotEntry b) {
        if ("miniapp".equalsIgnoreCase(b.type)) {
            MiniAppRegistry.INSTANCE.open(this, b.name);
            return;
        }
        Intent i = new Intent(this, ChatKitChatActivity.class);
        i.putExtra(ChatKitChatActivity.EXTRA_PEER, b.jid);
        startActivity(i);
    }

    private void addItem(BotEntry b) {
        if ("miniapp".equalsIgnoreCase(b.type)) {
            // «Добавить» только устанавливает элемент: карточка меняет CTA на «Открыть»,
            // а запуск остаётся отдельным действием (клик по строке / кнопка «Запустить»).
            MiniAppRegistry.INSTANCE.install(this, b.name);
            // Уникальная установка на сервере (stats.installs_count / viewer.installed).
            CatalogApi.INSTANCE.install(this, b.name, (ok, body) -> { });
            Toast.makeText(this, R.string.detail_installed_ok, Toast.LENGTH_SHORT).show();
        } else {
            boolean now = BotFavorites.toggle(this, b.name);
            Toast.makeText(this, now ? R.string.bot_added_to_mine
                    : R.string.bot_removed_from_mine, Toast.LENGTH_SHORT).show();
            final String n = b.name;
            new Thread(() -> BotFavorites.setOnServer(this, n, now), "bot-fav-sync").start();
        }
        applyFilter(search.getText() == null ? "" : search.getText().toString());
    }

    /** Диалог фильтров: тип, категория, рейтинг от, сортировка, только рекомендуемые/установленные.
     *  Все группы — вертикальные внутри ScrollView, поэтому помещаются на любом экране. */
    private void openFilters() {
        final String query = search.getText() == null ? "" : search.getText().toString();
        final float density = getResources().getDisplayMetrics().density;
        int pad = (int) (18 * density);

        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad / 2, pad, pad / 2);
        // Glass sheet for the filter dialog: translucent surface + hairline rim.
        root.setBackgroundResource(R.drawable.bg_glass_sheet);

        // --- Тип ---
        root.addView(sectionLabel(getString(R.string.filter_type)));
        RadioGroup rgType = new RadioGroup(this);
        rgType.setOrientation(RadioGroup.VERTICAL);
        RadioButton rbAll = filterRadio(rgType, R.string.filter_type_all, "all".equals(filterTypeKey()));
        RadioButton rbBot = filterRadio(rgType, R.string.filter_type_bot, "bot".equals(filterType));
        RadioButton rbApp = filterRadio(rgType, R.string.filter_type_miniapp, "miniapp".equals(filterType));
        if (!rbAll.isChecked() && !rbBot.isChecked() && !rbApp.isChecked()) rbAll.setChecked(true);
        root.addView(rgType);

        // --- Категория (реальный выбор из категорий ленты, без свободного ввода) ---
        root.addView(sectionLabel(getString(R.string.filter_category)));
        RadioGroup rgCategory = new RadioGroup(this);
        rgCategory.setOrientation(RadioGroup.VERTICAL);
        RadioButton rcAll = filterRadio(rgCategory, R.string.filter_category_all,
                filterCategory == null || filterCategory.isEmpty());
        java.util.TreeSet<String> cats = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (BotEntry b : all) {
            if (b != null && b.category != null && !b.category.trim().isEmpty()) cats.add(b.category.trim());
        }
        if (filterCategory != null && !filterCategory.trim().isEmpty()) cats.add(filterCategory.trim());
        final RadioButton[] selectedCat = { rcAll };
        for (String c : cats) {
            RadioButton rb = filterRadio(rgCategory, 0, c.equalsIgnoreCase(filterCategory));
            rb.setText(categoryLabel(c));
            if (rb.isChecked()) selectedCat[0] = rb;
            rb.setTag(c);
            rb.setOnCheckedChangeListener((button, checked) -> {
                if (checked) selectedCat[0] = (RadioButton) button;
            });
        }
        rcAll.setOnCheckedChangeListener((button, checked) -> {
            if (checked) selectedCat[0] = rcAll;
        });
        root.addView(rgCategory);

        // --- Рейтинг от ---
        root.addView(sectionLabel(getString(R.string.filter_rating_min)));
        RadioGroup rgRating = new RadioGroup(this);
        rgRating.setOrientation(RadioGroup.VERTICAL);
        RadioButton rrAny = filterRadio(rgRating, R.string.filter_type_all, filterRatingMin <= 0);
        RadioButton[] rrStars = new RadioButton[5];
        for (int star = 1; star <= 5; star++) {
            rrStars[star - 1] = filterRadio(rgRating, 0,
                    Math.abs(filterRatingMin - star) < 0.01);
            rrStars[star - 1].setText(getString(R.string.bots_rating, star + ""));
        }
        root.addView(rgRating);

        // --- Сортировка ---
        root.addView(sectionLabel(getString(R.string.filter_sort)));
        RadioGroup rgSort = new RadioGroup(this);
        rgSort.setOrientation(RadioGroup.VERTICAL);
        RadioButton rsDefault = filterRadio(rgSort, R.string.sort_default, filterSort == SORT_DEFAULT);
        RadioButton rsPopular = filterRadio(rgSort, R.string.sort_popular, filterSort == SORT_POPULAR);
        RadioButton rsRating = filterRadio(rgSort, R.string.sort_rating, filterSort == SORT_RATING);
        RadioButton rsNew = filterRadio(rgSort, R.string.sort_new, filterSort == SORT_NEW);
        root.addView(rgSort);

        android.widget.CheckBox cbRec = new android.widget.CheckBox(this);
        cbRec.setText(R.string.filter_recommended);
        cbRec.setChecked(filterRecommendedOnly);
        cbRec.setTextColor(getColor(R.color.text_primary));
        cbRec.setMinHeight((int) (48 * density));
        root.addView(cbRec);

        android.widget.CheckBox cbInst = new android.widget.CheckBox(this);
        cbInst.setText(R.string.filter_installed);
        cbInst.setChecked(filterInstalledOnly);
        cbInst.setTextColor(getColor(R.color.text_primary));
        cbInst.setMinHeight((int) (48 * density));
        root.addView(cbInst);

        scroll.addView(root);

        new AlertDialog.Builder(this)
                .setTitle(R.string.filter_title)
                .setView(scroll)
                .setPositiveButton(R.string.filter_apply, (d, w) -> {
                    if (rbBot.isChecked()) {
                        currentTab = TAB_BOTS;
                        filterType = "bot";
                    } else if (rbApp.isChecked()) {
                        currentTab = TAB_APPS;
                        filterType = "miniapp";
                    } else {
                        // «Все» — показываем элементы выбранной вкладки.
                        filterType = "";
                    }
                    refreshTabs();
                    filterCategory = selectedCat[0].getTag() == null ? "" : String.valueOf(selectedCat[0].getTag());
                    filterRatingMin = -1;
                    for (int star = 1; star <= 5; star++) {
                        if (rrStars[star - 1].isChecked()) { filterRatingMin = star; break; }
                    }
                    filterSort = SORT_DEFAULT;
                    if (rsPopular.isChecked()) filterSort = SORT_POPULAR;
                    else if (rsRating.isChecked()) filterSort = SORT_RATING;
                    else if (rsNew.isChecked()) filterSort = SORT_NEW;
                    filterRecommendedOnly = cbRec.isChecked();
                    filterInstalledOnly = cbInst.isChecked();
                    updateFilterButton();
                    applyFilter(query);
                })
                .setNegativeButton(R.string.filter_reset, (d, w) -> {
                    filterType = "";
                    filterCategory = "";
                    filterRatingMin = -1;
                    filterSort = SORT_DEFAULT;
                    filterRecommendedOnly = false;
                    filterInstalledOnly = false;
                    updateFilterButton();
                    applyFilter(query);
                })
                .show();
    }

    private String filterTypeKey() {
        return filterType == null ? "" : filterType;
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setPadding(0, (int) (10 * getResources().getDisplayMetrics().density), 0, 0);
        tv.setTextColor(getColor(R.color.text_secondary));
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        return tv;
    }

    private RadioButton filterRadio(RadioGroup group, int textRes, boolean checked) {
        RadioButton rb = new RadioButton(this);
        rb.setId(View.generateViewId());
        if (textRes != 0) rb.setText(textRes);
        rb.setChecked(checked);
        rb.setTextColor(getColor(R.color.text_primary));
        rb.setTextSize(15);
        rb.setMinHeight((int) (48 * getResources().getDisplayMetrics().density));
        group.addView(rb);
        return rb;
    }

    private void updateFilterButton() {
        if (btnFilters == null) return;
        int count = 0;
        if (filterType != null && !filterType.isEmpty()) count++;
        if (filterCategory != null && !filterCategory.isEmpty()) count++;
        if (filterRatingMin > 0) count++;
        if (filterSort != SORT_DEFAULT) count++;
        if (filterRecommendedOnly) count++;
        if (filterInstalledOnly) count++;
        btnFilters.setText(count > 0
                ? getString(R.string.filter_title_count, count)
                : getString(R.string.filter_title));
        btnFilters.setSelected(count > 0);
    }


    private void applyFilter(String q) {
        String own = null;
        try { own = XmppManager.get(this).ownBareJid(); } catch (Throwable ignored) {}
        ownCache = own;
        String query = q == null ? "" : q;
        List<BotEntry> filtered = new ArrayList<>();
        final java.util.Map<BotEntry, Integer> matchScores = new java.util.HashMap<>();
        for (BotEntry b : all) {
            if (b == null) continue;
            if (!shelfMatch(b)) continue;
            if (!typeMatch(b)) continue;
            if (!categoryMatch(b)) continue;
            if (!ratingMatch(b)) continue;
            if (filterRecommendedOnly && !recommendedItem(b)) continue;
            if (filterInstalledOnly && !itemInstalled(b)) continue;
            int s = botScore(b, query);
            if (s >= 0) {
                filtered.add(b);
                matchScores.put(b, s);
            }
        }
        Set<String> favs = com.haligali.messenger.util.BotFavorites.load(this);
        Set<String> chatting = new HashSet<>();
        try {
            for (com.haligali.messenger.model.Conversation cv
                    : com.haligali.messenger.data.ChatStore.conversations()) {
                if (cv != null && cv.peer != null && Usernames.isBot(cv.peer)) {
                    chatting.add(normJid(cv.peer));
                }
            }
        } catch (Throwable ignored) {}
        favCache = favs;
        chatCache = chatting;

        rows.clear();
        boolean shelfMode = currentShelf != SHELF_ALL;
        if (shelfMode) {
            rows.add(shelfTitle());
            rows.addAll(sortShelf(filtered, matchScores, query));
            if (loadFailed) {
                showStatus(getString(R.string.bots_load_failed));
            } else if (rows.size() <= 1) {
                showStatus(getString(R.string.bots_no_results) + "\n" + getString(R.string.bots_try_other));
            } else {
                hideStatus();
            }
        } else {
            Sections sec = partition(filtered, own, favs, chatting);
            // Internal rank only (never displayed): log-installs + Bayesian
            // rating (server avg already shrunk toward the 3.5 prior; bots
            // without votes sit at the prior). Featured bots pin to the top
            // of their section, visibly badged elsewhere — not a silent boost.
            final Comparator<BotEntry> byDefault = (a, b) -> {
                if (a.featured != b.featured) return a.featured ? -1 : 1;
                double ra = rankOf(a), rb = rankOf(b);
                if (ra != rb) return Double.compare(rb, ra);
                if (installsShown(a) != installsShown(b)) return Integer.compare(installsShown(b), installsShown(a));
                if (a.ratingCount != b.ratingCount) return Integer.compare(b.ratingCount, a.ratingCount);
                return a.displayName.compareToIgnoreCase(b.displayName);
            };
            Comparator<BotEntry> byInstalls = (a, b) -> {
                if (installsShown(a) != installsShown(b)) return Integer.compare(installsShown(b), installsShown(a));
                return byDefault.compare(a, b);
            };
            Comparator<BotEntry> byRating = (a, b) -> {
                double ra = (a.ratingCount > 0 && a.ratingAvg >= 0) ? a.ratingAvg : -1;
                double rb = (b.ratingCount > 0 && b.ratingAvg >= 0) ? b.ratingAvg : -1;
                if (ra != rb) return Double.compare(rb, ra);
                if (a.ratingCount != b.ratingCount) return Integer.compare(b.ratingCount, a.ratingCount);
                return byDefault.compare(a, b);
            };
            Comparator<BotEntry> byNew = (a, b) -> {
                int c = b.created.compareToIgnoreCase(a.created);
                if (c != 0) return c;
                return byDefault.compare(a, b);
            };
            final Comparator<BotEntry> baseRank;
            switch (filterSort) {
                case SORT_POPULAR: baseRank = byInstalls; break;
                case SORT_RATING: baseRank = byRating; break;
                case SORT_NEW: baseRank = byNew; break;
                default: baseRank = byDefault; break;
            }
            // With an active query, relevance comes first; the internal rank
            // stays the tiebreak. Empty query keeps the sort order untouched.
            final Comparator<BotEntry> byMatch = query.trim().isEmpty() ? baseRank : (a, b) -> {
                int sa = matchScores.getOrDefault(a, 0);
                int sb2 = matchScores.getOrDefault(b, 0);
                if (sa != sb2) return Integer.compare(sb2, sa);
                return baseRank.compare(a, b);
            };
            sec.created.sort(byMatch);
            sec.shelf.sort((a, b) -> {
                boolean fa = favs.contains(normName(a.name));
                boolean fb = favs.contains(normName(b.name));
                if (fa != fb) return fa ? -1 : 1;
                return byMatch.compare(a, b);
            });
            sec.system.sort((a, b) -> {
                int ra = systemBotRank(a.name);
                int rb = systemBotRank(b.name);
                if (ra != rb) return Integer.compare(ra, rb);
                return byMatch.compare(a, b);
            });
            sec.catalog.sort(byMatch);

            if (!sec.created.isEmpty()) {
                rows.add(getString(R.string.bots_created_section));
                rows.addAll(sec.created);
            }
            if (!sec.shelf.isEmpty()) {
                rows.add(getString(R.string.bots_my_section));
                rows.addAll(sec.shelf);
            }
            if (!sec.system.isEmpty()) {
                rows.add(getString(R.string.bots_system_section));
                rows.addAll(sec.system);
            }
            if (!sec.catalog.isEmpty()) {
                rows.add(getString(R.string.bots_global_section));
                rows.addAll(sec.catalog);
            }
            if (rows.isEmpty()) {
                if (all.isEmpty()) {
                    showStatus(getString(R.string.catalog_empty_title) + "\n" + getString(R.string.catalog_empty_subtitle));
                } else {
                    showStatus(getString(R.string.bots_no_results) + "\n" + getString(R.string.bots_try_other));
                }
            } else if (loadFailed) {
                showStatus(getString(R.string.bots_load_failed));
            } else {
                hideStatus();
            }
        }
        renderRows();
    }

    /** Сортировка пула для полки. */
    private List<BotEntry> sortShelf(List<BotEntry> pool,
                                     final java.util.Map<BotEntry, Integer> matchScores, String query) {
        String q = query == null ? "" : query;
        Comparator<BotEntry> base;
        switch (currentShelf) {
            case SHELF_POPULAR:
                base = (a, b) -> {
                    if (installsShown(a) != installsShown(b)) return Integer.compare(installsShown(b), installsShown(a));
                    return rankTie(a, b);
                };
                break;
            case SHELF_TRENDING:
                base = (a, b) -> {
                    int ta = a.trendRank > 0 ? a.trendRank : Integer.MAX_VALUE;
                    int tb = b.trendRank > 0 ? b.trendRank : Integer.MAX_VALUE;
                    if (ta != tb) return Integer.compare(ta, tb);
                    int scoreA = installsShown(a) * 2 + a.commentsCount * 3 + a.ratingCount;
                    int scoreB = installsShown(b) * 2 + b.commentsCount * 3 + b.ratingCount;
                    if (scoreA != scoreB) return Integer.compare(scoreB, scoreA);
                    return rankTie(a, b);
                };
                break;
            case SHELF_NEW:
                base = (a, b) -> {
                    int c = b.created.compareToIgnoreCase(a.created);
                    if (c != 0) return c;
                    return rankTie(a, b);
                };
                break;
            default: // SHELF_RECOMMENDED
                base = (a, b) -> {
                    if (a.featured != b.featured) return a.featured ? -1 : 1;
                    double ra = rankOf(a), rb = rankOf(b);
                    if (ra != rb) return Double.compare(rb, ra);
                    return rankTie(a, b);
                };
                break;
        }
        if (!q.trim().isEmpty()) {
            final Comparator<BotEntry> baseRank = base;
            pool.sort((a, b) -> {
                int sa = matchScores.getOrDefault(a, 0);
                int sb2 = matchScores.getOrDefault(b, 0);
                if (sa != sb2) return Integer.compare(sb2, sa);
                return baseRank.compare(a, b);
            });
        } else {
            pool.sort(base);
        }
        return pool;
    }

    private static int rankTie(BotEntry a, BotEntry b) {
        if (a.installs != b.installs) return Integer.compare(b.installs, a.installs);
        return a.displayName.compareToIgnoreCase(b.displayName);
    }

    private static boolean matches(BotEntry b, String query) {
        return botScore(b, query) >= 0;
    }

    /** Tokenized, tag-aware relevance score (-1 = no match). Every query
     *  token must match; "#tag" tokens are tag filters, plain tokens are
     *  weighted across name / @handle / tags / description+about+commands. */
    private static int botScore(BotEntry b, String query) {
        if (b == null) return -1;
        if (query == null || query.trim().isEmpty()) return 0;
        java.util.List<String> tags = SearchTokens.withExtracted(
                b.tags, b.description, b.about);
        String text = b.description + " " + b.about + " " + b.owner + " " + b.commandsText();
        return SearchTokens.score(
                query, b.displayName, b.name, tags, text);
    }

    private void showStatus(String text) {
        if (status == null) return;
        status.setText(text);
        status.setVisibility(View.VISIBLE);
    }

    private void hideStatus() {
        if (status == null) return;
        status.setVisibility(View.GONE);
    }

    private static String fetchText(String url, int maxBytes) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Hydra-Bots/1.0");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > maxBytes) throw new Exception("catalog too large");
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void renderRows() {
        if (listContainer == null) return;
        listContainer.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        for (Object row : rows) {
            if (row instanceof String) {
                View header = inflater.inflate(R.layout.item_bot_section, listContainer, false);
                ((TextView) header).setText((String) row);
                listContainer.addView(header);
            } else if (row instanceof BotEntry) {
                listContainer.addView(bindBotRow(inflater, (BotEntry) row));
            }
        }
    }

    private View bindBotRow(LayoutInflater inflater, BotEntry b) {
        View v = inflater.inflate(R.layout.item_bot_catalog, listContainer, false);
        TextView avatar = v.findViewById(R.id.avatar);
        ImageView avatarPhoto = v.findViewById(R.id.avatarPhoto);
        TextView name = v.findViewById(R.id.name);
        TextView desc = v.findViewById(R.id.description);
        TextView stats = v.findViewById(R.id.stats);
        LinearLayout badges = v.findViewById(R.id.badges);
        Button cta = v.findViewById(R.id.botCta);

        String title = b.displayName == null || b.displayName.isEmpty() ? b.name : b.displayName;
        String at = Usernames.atName(b.jid);
        if (at.isEmpty()) at = "@" + b.name;
        name.setText(title);
        String d = b.description != null && !b.description.trim().isEmpty() ? b.description.trim()
                : (b.about != null ? b.about.trim() : "");
        desc.setText(d.isEmpty() ? at : d);

        // Ярлыки полки (Рекомендуемое, Популярное, Новое, Тренд и т.п.).
        if (badges != null) {
            badges.removeAllViews();
            if (b.badges != null && !b.badges.isEmpty()) {
                badges.setVisibility(View.VISIBLE);
                final float density = getResources().getDisplayMetrics().density;
                int margin = (int) (6 * density);
                int shown = 0;
                for (String key : b.badges) {
                    if (key == null || key.trim().isEmpty()) continue;
                    String label = ("trend".equals(key) && b.trendRank > 0)
                            ? getString(R.string.badge_trend_rank, b.trendRank)
                            : badgeLabel(key);
                    if (label == null || label.isEmpty() || label.equals(key) && !knownBadge(key)) continue;
                    boolean accent = "recommended".equals(key) || "featured".equals(key);
                    TextView chip = new TextView(BotsActivity.this);
                    chip.setText(label);
                    chip.setBackgroundResource(accent ? R.drawable.bg_badge_soft : R.drawable.bg_badge_neutral);
                    chip.setTextSize(11f);
                    chip.setTextColor(getColor(accent ? R.color.hg_primary_text : R.color.text_secondary));
                    chip.setSingleLine(true);
                    chip.setIncludeFontPadding(false);
                    chip.setPadding((int) (8 * density), (int) (3 * density),
                            (int) (8 * density), (int) (3 * density));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.setMargins(0, 0, margin, 0);
                    chip.setLayoutParams(lp);
                    badges.addView(chip);
                    if (++shown >= 3) break;
                }
                if (shown == 0) badges.setVisibility(View.GONE);
            } else {
                badges.setVisibility(View.GONE);
            }
        }

        // Метрики: категория · рейтинг · установки · отзывы.
        // Нулевые значения не показываем — никаких «★ 0.0 (0)» и пустых счётчиков.
        java.util.List<String> statsParts = new java.util.ArrayList<>();
        String cat = categoryLabel(b.category);
        if (!cat.isEmpty()) statsParts.add(cat);
        if (b.ratingCount > 0 && b.ratingAvg >= 0) {
            statsParts.add(getString(R.string.bots_rating, formatRating(b.ratingAvg)) + " (" + b.ratingCount + ")");
        }
        int inst = installsShown(b);
        if (inst > 0) {
            statsParts.add(getResources().getQuantityString(R.plurals.catalog_installs_count, inst, inst));
        }
        if (b.commentsCount > 0) {
            statsParts.add(getResources().getQuantityString(R.plurals.catalog_comments_count,
                    b.commentsCount, b.commentsCount));
        }
        stats.setText(android.text.TextUtils.join(" · ", statsParts));
        stats.setVisibility(statsParts.isEmpty() ? View.GONE : View.VISIBLE);
        // Тип элемента: бейдж "бот" / "мини-приложение".
        TextView typeBadge = v.findViewById(R.id.botBadge);
        if (typeBadge != null) {
            if ("miniapp".equalsIgnoreCase(b.type)) {
                typeBadge.setText(R.string.tag_miniapp);
                typeBadge.setBackgroundResource(R.drawable.tag_miniapp);
            } else {
                typeBadge.setText(R.string.tag_bot);
                typeBadge.setBackgroundResource(R.drawable.tag_bot);
            }
        }
        TextView stateBadge = v.findViewById(R.id.botStateBadge);
        if (stateBadge != null) {
            String state = null;
            if (b.isMine(ownCache)) state = getString(R.string.bot_badge_mine);
            else if (favCache.contains(normName(b.name))) state = getString(R.string.bot_badge_fav);
            else if (chatCache.contains(normJid(b.jid))) state = getString(R.string.bot_badge_chats);
            if (state == null) {
                stateBadge.setVisibility(View.GONE);
            } else {
                stateBadge.setText(state);
                stateBadge.setVisibility(View.VISIBLE);
            }
        }

        // CTA:
        //  mini-app: «Добавить» → после установки «Открыть»;
        //  бот: «Добавить» → после добавления в избранное «Добавлено» (клик открывает чат).
        boolean installedNow = itemInstalled(b);
        boolean isApp = "miniapp".equalsIgnoreCase(b.type);
        if (cta != null) {
            cta.setVisibility(View.VISIBLE);
            if (isApp) {
                cta.setBackgroundResource(R.drawable.bg_btn_primary);
                cta.setTextColor(getColor(R.color.hg_on_primary_container));
                if (installedNow) {
                    cta.setText(R.string.cta_open);
                    cta.setOnClickListener(v2 -> openItem(b));
                } else {
                    cta.setText(R.string.cta_add);
                    cta.setOnClickListener(v2 -> addItem(b));
                }
            } else {
                if (installedNow) {
                    cta.setText(R.string.cta_added);
                    cta.setBackgroundResource(R.drawable.bg_btn_outline);
                    cta.setTextColor(getColor(R.color.hg_primary));
                    cta.setOnClickListener(v2 -> openItem(b));
                } else {
                    cta.setText(R.string.cta_add);
                    cta.setBackgroundResource(R.drawable.bg_btn_primary);
                    cta.setTextColor(getColor(R.color.hg_on_primary_container));
                    cta.setOnClickListener(v2 -> addItem(b));
                }
            }
        }

        Bitmap bmp = AvatarStore.load(BotsActivity.this, b.jid);
        int sysAvatar = systemBotAvatarRes(b.name);
        if (bmp != null) {
            avatarPhoto.setImageBitmap(bmp);
            avatarPhoto.setVisibility(View.VISIBLE);
            if (avatar != null) avatar.setVisibility(View.GONE);
            avatarPhoto.setClipToOutline(true);
        } else if (sysAvatar != 0 && avatarPhoto != null) {
            avatarPhoto.setImageResource(sysAvatar);
            avatarPhoto.setVisibility(View.VISIBLE);
            avatarPhoto.setClipToOutline(true);
            if (avatar != null) avatar.setVisibility(View.GONE);
        } else if (b.photoUrl != null && (b.photoUrl.startsWith("http://") || b.photoUrl.startsWith("https://"))) {
            // Загружаем логотип mini-app по URL и кешируем как avatar.
            avatarPhoto.setVisibility(View.GONE);
            if (avatar != null) {
                avatar.setVisibility(View.VISIBLE);
                String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase(Locale.getDefault());
                avatar.setText(letter);
            }
            final String photoUrl = b.photoUrl;
            final String jidKey = b.jid;
            final ImageView target = avatarPhoto;
            final TextView fallback = avatar;
            target.setTag(photoUrl);
            new Thread(() -> {
                try {
                    java.net.URL url = new java.net.URL(photoUrl);
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) url.openConnection();
                    c.setConnectTimeout(7000);
                    c.setReadTimeout(10000);
                    c.setRequestProperty("Accept", "image/png,image/*;q=0.8,*/*;q=0.5");
                    c.connect();
                    if (c.getResponseCode() != 200) return;
                    byte[] bytes;
                    try (java.io.InputStream in = c.getInputStream(); java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
                        byte[] buf = new byte[8192];
                        int n; int total = 0;
                        while ((n = in.read(buf)) > 0) {
                            bos.write(buf, 0, n);
                            total += n;
                            if (total > 1024 * 1024) return; // защита от больших файлов
                        }
                        bytes = bos.toByteArray();
                    }
                    Bitmap decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (decoded == null) return;
                    AvatarStore.save(BotsActivity.this, jidKey, bytes);
                    runOnUiThread(() -> {
                        if (!photoUrl.equals(target.getTag())) return;
                        target.setImageBitmap(decoded);
                        target.setVisibility(View.VISIBLE);
                        target.setClipToOutline(true);
                        if (fallback != null) fallback.setVisibility(View.GONE);
                    });
                } catch (Throwable t) {
                    DiagLog.w("BOTS", "miniapp logo load failed " + t);
                }
            }, "miniapp-logo-load").start();
        } else {
            avatarPhoto.setVisibility(View.GONE);
            if (avatar != null) {
                avatar.setVisibility(View.VISIBLE);
                String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase(Locale.getDefault());
                avatar.setText("botfather".equals(b.name) ? "🤖" : letter);
            }
        }
        v.setOnClickListener(view -> onRowClick(b));
        v.setOnLongClickListener(view -> onRowLongClick(b));
        return v;
    }

    private void onRowClick(BotEntry b) {
        if (b == null) return;
        com.haligali.messenger.miniapp.MiniApp app =
                com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.byId(b.name);
        if (app != null || "miniapp".equalsIgnoreCase(b.type)) {
            // Нажатие по мини-приложению открывает детальную страницу.
            Intent i = new Intent(BotsActivity.this, CatalogDetailActivity.class);
            i.putExtra(CatalogDetailActivity.EXTRA_ENTRY, b);
            startActivity(i);
            return;
        }
        startActivity(b.profileIntent(this));
    }

    private boolean onRowLongClick(BotEntry b) {
        if (b == null || b.isMine(ownCache)) return false;
        boolean nowFav = com.haligali.messenger.util.BotFavorites.toggle(this, b.name);
        Toast.makeText(this, nowFav ? R.string.bot_added_to_mine
                : R.string.bot_removed_from_mine, Toast.LENGTH_SHORT).show();
        final boolean f = nowFav;
        final String n = b.name;
        new Thread(() -> com.haligali.messenger.util.BotFavorites.setOnServer(this, n, f),
                "bot-fav-sync").start();
        applyFilter(search.getText() == null ? "" : search.getText().toString());
        return true;
    }


    private String badgeLabel(String key) {
        if (key == null) return "";
        switch (key) {
            case "recommended": return getString(R.string.shelf_recommended);
            case "popular": return getString(R.string.shelf_popular);
            case "new": return getString(R.string.shelf_new);
            case "trend": return getString(R.string.badge_trend);
            case "featured": return getString(R.string.badge_featured);
            default: return key;
        }
    }

    private static boolean knownBadge(String key) {
        if (key == null) return false;
        switch (key) {
            case "recommended":
            case "popular":
            case "new":
            case "trend":
            case "featured":
                return true;
            default:
                return false;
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

    private static String formatRating(double avg) {
        return String.format(Locale.ROOT, "%.1f", avg);
    }

    /** Internal catalog rank (never displayed): log-installs + rating. */
    static double rankOf(BotEntry b) {
        int installs = b.installsCount > 0 ? b.installsCount : (b.installs > 0 ? b.installs : b.users);
        double bayes = (b.ratingCount > 0 && b.ratingAvg >= 0) ? b.ratingAvg : 3.5;
        return 8.0 * Math.log10(Math.max(installs, 1)) + 5.0 * bayes;
    }
}
