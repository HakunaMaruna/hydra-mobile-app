package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.Usernames;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Base64;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Bots island tab: my bots first, then the global catalog (BotFather pinned). */
public class BotsActivity extends AppCompatActivity {
    private static final String[] CATALOG_URLS = {
            "https://hydrachat.online/bots/catalog.json",
            "https://panel.hydrachat.online/api/public/bots"
    };
    private static final int TYPE_HEADER = 0;
    private static final int TYPE_BOT = 1;

    private EditText search;
    private View clearBtn;
    private ProgressBar progress;
    private TextView status;
    private ListView list;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<BotEntry> all = new ArrayList<>();
    private final List<Object> rows = new ArrayList<>();
    private BotAdapter adapter;
    private boolean loadFailed;
    private Set<String> favCache = new HashSet<>();
    private Set<String> chatCache = new HashSet<>();
    private String ownCache = null;

    public static final class BotEntry {
        public String name = "";
        public String jid = "";
        public String displayName = "";
        public String owner = "";
        public boolean system;
        public boolean featured;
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
        public int messagesSent;
        public int updates;
        public String lastActiveAt = "";
        public double ratingAvg = -1;
        public double ratingRawAvg = -1;
        public int ratingCount;
        public int score;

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
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        list = findViewById(R.id.list);

        adapter = new BotAdapter();
        list.setAdapter(adapter);
        findViewById(R.id.back).setOnClickListener(v -> BottomIsland.finishWithTransition(this));
        View myMiniApps = findViewById(R.id.myMiniApps);
        if (myMiniApps != null) myMiniApps.setOnClickListener(v ->
                startActivity(new Intent(this, MyMiniAppsActivity.class)));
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
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return;
            Object row = rows.get(position);
            if (row instanceof BotEntry) {
                BotEntry b = (BotEntry) row;
                com.haligali.messenger.miniapp.MiniApp app =
                        com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.byId(b.name);
                if (app != null) {
                    com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.install(BotsActivity.this, b.name);
                    app.open(BotsActivity.this);
                    return;
                }
                startActivity(b.profileIntent(this));
            }
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return false;
            Object row = rows.get(position);
            if (!(row instanceof BotEntry)) return false;
            BotEntry b = (BotEntry) row;
            if (b.isMine(ownCache)) return false;
            boolean nowFav = com.haligali.messenger.util.BotFavorites.toggle(this, b.name);
            Toast.makeText(this, nowFav ? R.string.bot_added_to_mine
                    : R.string.bot_removed_from_mine, Toast.LENGTH_SHORT).show();
            final boolean f = nowFav;
            final String n = b.name;
            new Thread(() -> com.haligali.messenger.util.BotFavorites.setOnServer(this, n, f),
                    "bot-fav-sync").start();
            applyFilter(search.getText() == null ? "" : search.getText().toString());
            return true;
        });

        BottomIsland.attach(this, BottomIsland.TAB_BOTS);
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

    private void loadCatalog() {
        progress.setVisibility(View.VISIBLE);
        hideStatus();
        new Thread(() -> {
            List<BotEntry> res = null;
            for (String url : CATALOG_URLS) {
                // The panel caps requests per IP, and the same catalog is
                // fetched by search and the channel list: take one of the
                // device-wide slots before opening a connection.
                if (!com.haligali.messenger.util.RequestGate.PANEL.acquire(3000)) {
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
                    com.haligali.messenger.util.RequestGate.PANEL.release();
                }
            }
            final boolean failed = res == null || res.isEmpty();
            final List<BotEntry> result = failed ? fallbackBots() : res;
            if (!failed) ensureSystemBots(result);
            mergeMyBots(result);
            try { com.haligali.messenger.util.BotFavorites.fetchFromServer(BotsActivity.this); }
            catch (Throwable ignored) {}
            ui.post(() -> {
                progress.setVisibility(View.GONE);
                loadFailed = failed;
                all.clear();
                all.addAll(result);
                applyFilter(search.getText() == null ? "" : search.getText().toString());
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
            java.util.List<com.haligali.messenger.miniapp.MiniAppManifest> catalog =
                    com.haligali.messenger.miniapp.MiniAppCatalog.INSTANCE.loadCached(this);
            if (catalog == null || catalog.isEmpty()) {
                catalog = com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.getManifests();
            }
            if (catalog == null || catalog.isEmpty()) {
                catalog = com.haligali.messenger.miniapp.MiniAppCatalog.INSTANCE.fallback();
            }
            int rank = 27;
            for (com.haligali.messenger.miniapp.MiniAppManifest m : catalog) {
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
                e.tags.add("app");
                e.description = sub;
                e.installs = m.getInstalls();
                e.users = m.getUsers();
                e.ratingAvg = m.getRatingAvg();
                e.ratingCount = m.getRatingCount();
                e.featured = m.getFeatured() || m.getRecommended();
                out.add(e);
            }
        } catch (Throwable t) {
            // fallback: хотя бы валюту
            BotEntry currency = systemBot("currency_app", "Курс валют",
                    "Актуальный курс валют", "Мини-приложение: курс валют", 26);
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
            java.util.List<com.haligali.messenger.miniapp.MiniAppManifest> catalog =
                    com.haligali.messenger.miniapp.MiniAppCatalog.INSTANCE.loadCached(this);
            if (catalog == null) catalog = com.haligali.messenger.miniapp.MiniAppCatalog.INSTANCE.fallback();
            for (com.haligali.messenger.miniapp.MiniAppManifest m : catalog) {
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
            b.system = o.optBoolean("system", false);
            b.featured = o.optBoolean("featured", false);
            b.description = o.optString("description", "");
            b.about = o.optString("about", "");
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
                    String tag = com.haligali.messenger.util.SearchTokens.normTag(
                            tagsArr.optString(t, ""));
                    if (!tag.isEmpty() && !b.tags.contains(tag)
                            && b.tags.size() < com.haligali.messenger.util.SearchTokens.MAX_TAGS) {
                        b.tags.add(tag);
                    }
                }
            }
            JSONObject stats = o.optJSONObject("stats");
            if (stats != null) {
                b.users = stats.optInt("users", 0);
                // installs = distinct non-owner users (generated catalog);
                // falls back to the legacy users counter on old snapshots.
                b.installs = stats.has("installs") ? stats.optInt("installs", 0) : b.users;
                b.messagesSent = stats.optInt("messagesSent", 0);
                b.updates = stats.optInt("updates", 0);
                b.lastActiveAt = stats.optString("lastActiveAt", "");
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

    /** Pure sectioning for the bots list (unit-tested): created > favorite > system > chatting(shelf) > catalog. */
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

    private void applyFilter(String q) {
        String own = null;
        try { own = XmppManager.get(this).ownBareJid(); } catch (Throwable ignored) {}
        ownCache = own;
        String query = q == null ? "" : q;
        List<BotEntry> filtered = new ArrayList<>();
        final java.util.Map<BotEntry, Integer> matchScores = new java.util.HashMap<>();
        for (BotEntry b : all) {
            if (b == null) continue;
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
        Sections sec = partition(filtered, own, favs, chatting);
        // Internal rank only (never displayed): log-installs + Bayesian
        // rating (server avg already shrunk toward the 3.5 prior; bots
        // without votes sit at the prior). Featured bots pin to the top
        // of their section, visibly badged elsewhere — not a silent boost.
        Comparator<BotEntry> byScore = (a, b) -> {
            if (a.featured != b.featured) return a.featured ? -1 : 1;
            double ra = rankOf(a), rb = rankOf(b);
            if (ra != rb) return Double.compare(rb, ra);
            if (a.installs != b.installs) return Integer.compare(b.installs, a.installs);
            if (a.ratingCount != b.ratingCount) return Integer.compare(b.ratingCount, a.ratingCount);
            return a.displayName.compareToIgnoreCase(b.displayName);
        };
        // With an active query, relevance comes first (exact name/tag hits
        // above incidental description matches); the internal rank stays
        // the tiebreak. Empty query keeps today's rank order untouched.
        final Comparator<BotEntry> baseRank = byScore;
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

        rows.clear();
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
            showStatus(all.isEmpty() ? getString(R.string.bots_empty) : getString(R.string.bots_not_found));
        } else if (loadFailed) {
            showStatus(getString(R.string.bots_load_failed));
        } else {
            hideStatus();
        }
        if (adapter != null) adapter.notifyDataSetChanged();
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
        java.util.List<String> tags = com.haligali.messenger.util.SearchTokens.withExtracted(
                b.tags, b.description, b.about);
        String text = b.description + " " + b.about + " " + b.owner + " " + b.commandsText();
        return com.haligali.messenger.util.SearchTokens.score(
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

    private class BotAdapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) {
            return rows.get(position) instanceof String ? TYPE_HEADER : TYPE_BOT;
        }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Object row = rows.get(position);
            if (row instanceof String) {
                View v = convertView;
                if (v == null || v.getId() != R.id.sectionTitle) {
                    v = LayoutInflater.from(BotsActivity.this).inflate(R.layout.item_bot_section, parent, false);
                }
                ((TextView) v).setText((String) row);
                return v;
            }
            BotEntry b = (BotEntry) row;
            View v = convertView;
            if (v == null || v.findViewById(R.id.name) == null) {
                v = LayoutInflater.from(BotsActivity.this).inflate(R.layout.item_bot_catalog, parent, false);
            }
            TextView avatar = v.findViewById(R.id.avatar);
            ImageView avatarPhoto = v.findViewById(R.id.avatarPhoto);
            TextView name = v.findViewById(R.id.name);
            TextView desc = v.findViewById(R.id.description);
            TextView stats = v.findViewById(R.id.stats);

            String title = b.displayName == null || b.displayName.isEmpty() ? b.name : b.displayName;
            String at = Usernames.atName(b.jid);
            if (at.isEmpty()) at = "@" + b.name;
            name.setText(title + "  " + at);
            String d = b.description != null && !b.description.trim().isEmpty() ? b.description.trim()
                    : (b.about != null ? b.about.trim() : "");
            desc.setText(d.isEmpty() ? at : d);

            // Evidence only: installs when someone uses the bot, stars when
            // someone rated it (Bayesian avg from the server). Zero stats
            // render as nothing — never "0 польз. · 0 сообщ." or an index.
            java.util.List<String> statsParts = new java.util.ArrayList<>();
            int installsShown = b.installs > 0 ? b.installs : b.users;
            if (installsShown > 0) {
                statsParts.add(getString(R.string.bots_stats_users, installsShown));
            }
            if (b.ratingCount > 0 && b.ratingAvg >= 0) {
                statsParts.add("★ " + formatRating(b.ratingAvg) + " (" + b.ratingCount + ")");
            }
            stats.setText(android.text.TextUtils.join(" · ", statsParts));
            stats.setVisibility(statsParts.isEmpty() ? View.GONE : View.VISIBLE);
            // Мини-приложения показываются с ярлыком "app", а не "бот".
            TextView typeBadge = v.findViewById(R.id.botBadge);
            if (typeBadge != null) {
                if (b.tags.contains("app") || com.haligali.messenger.miniapp.MiniAppRegistry.INSTANCE.byId(b.name) != null) {
                    typeBadge.setText("app");
                } else {
                    typeBadge.setText(R.string.tag_bot);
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
            } else {
                avatarPhoto.setVisibility(View.GONE);
                if (avatar != null) {
                    avatar.setVisibility(View.VISIBLE);
                    String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase(Locale.getDefault());
                    avatar.setText("botfather".equals(b.name) ? "🤖" : letter);
                }
            }
            return v;
        }
    }

    private static String formatRating(double avg) {
        return String.format(Locale.ROOT, "%.1f", avg);
    }

    /** Internal catalog rank (never displayed): log-installs + rating. */
    static double rankOf(BotEntry b) {
        int installs = b.installs > 0 ? b.installs : b.users;
        double bayes = (b.ratingCount > 0 && b.ratingAvg >= 0) ? b.ratingAvg : 3.5;
        return 8.0 * Math.log10(Math.max(installs, 1)) + 5.0 * bayes;
    }
}
