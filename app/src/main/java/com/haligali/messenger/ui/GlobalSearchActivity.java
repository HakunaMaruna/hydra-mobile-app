package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.SearchTokens;
import com.haligali.messenger.util.Usernames;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.haligali.messenger.util.Str;

public class GlobalSearchActivity extends BaseActivity {

    private String[] tabs() {
        return new String[]{Str.get(R.string.search_tab_chats), Str.get(R.string.search_tab_channels), Str.get(R.string.search_tab_apps), Str.get(R.string.search_tab_people), Str.get(R.string.search_tab_spaces), Str.get(R.string.search_tab_messages)};
    }

    private EditText search;
    private View clearBtn;
    private ProgressBar progress;
    private View status;
    private TextView statusTitle;
    private RecyclerView list;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private int currentTab = 0;
    private final List<TextView> tabViews = new ArrayList<>();

    // Data sources
    private final List<Conversation> chatItems = new ArrayList<>();
    private final List<com.haligali.messenger.model.Channel> channelItems = new ArrayList<>();
    private final List<BotRow> botItems = new ArrayList<>();
    private final List<String> userItems = new ArrayList<>();
    private final List<SpaceRow> spaceItems = new ArrayList<>();
    private final List<MsgItem> messageItems = new ArrayList<>();

    private final List<Object> results = new ArrayList<>();
    private ResultAdapter adapter;

    private final Runnable searchRunnable = new Runnable() {
        @Override public void run() { apply(); }
    };

    private String query = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_global_search);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        search = findViewById(R.id.search);
        clearBtn = findViewById(R.id.clear);
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        if (status != null) {
            statusTitle = status.findViewById(R.id.emptyStateTitle);
            ImageView statusIcon = status.findViewById(R.id.emptyStateIcon);
            if (statusIcon != null) statusIcon.setImageResource(R.drawable.ic_search);
        }
        list = findViewById(R.id.list);

        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new ResultAdapter();
        list.setAdapter(adapter);

        android.widget.LinearLayout tabsLayout = findViewById(R.id.tabs);
        for (int i = 0; i < tabs().length; i++) {
            final int idx = i;
            TextView tv = new TextView(this);
            tv.setText(tabs()[i]);
            tv.setPadding(dp(14), dp(8), dp(14), dp(8));
            tv.setTextSize(14);
            tv.setBackgroundResource(R.drawable.bg_tab_ripple);
            tv.setOnClickListener(v -> {
                if (currentTab == idx) return;
                currentTab = idx;
                updateTabs();
                apply();
                crossFadeList();
            });
            tabsLayout.addView(tv);
            tabViews.add(tv);
        }
        updateTabs();

        if (clearBtn != null) {
            clearBtn.setContentDescription(getString(R.string.clear));
            clearBtn.setOnClickListener(v -> {
                search.setText("");
                search.requestFocus();
            });
        }

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s == null ? "" : s.toString();
                updateClear();
                ui.removeCallbacks(searchRunnable);
                ui.postDelayed(searchRunnable, 250);
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        for (Conversation c : ChatStore.conversations()) {
            if (c != null && !ChatStore.isEventsPeer(c.peer)) chatItems.add(c);
        }

        loadChannels();
        loadBots();
        loadSpaces();
    }

    private void updateTabs() {
        for (int i = 0; i < tabViews.size(); i++) {
            TextView tv = tabViews.get(i);
            if (i == currentTab) {
                tv.setTextColor(getColor(R.color.chats_accent));
                com.haligali.messenger.util.FontPrefs.applyStyle(tv, android.graphics.Typeface.BOLD);
            } else {
                tv.setTextColor(getColor(R.color.text_secondary));
                com.haligali.messenger.util.FontPrefs.applyStyle(tv, android.graphics.Typeface.NORMAL);
            }
        }
    }

    private void updateClear() {
        if (clearBtn == null) return;
        clearBtn.setVisibility((query != null && query.length() > 0) ? View.VISIBLE : View.GONE);
    }

    private void loadChannels() {
        new Thread(() -> {
            List<com.haligali.messenger.model.Channel> res = new ArrayList<>();
            try {
                List<com.haligali.messenger.model.Channel> r = XmppManager.get(this).listChannelCatalog();
                if (r != null) res.addAll(r);
            } catch (Throwable ignored) {}
            ui.post(() -> { channelItems.clear(); channelItems.addAll(res); if (currentTab == 1) apply(); });
        }, "gs-channels").start();
    }

    private static final String PANEL_BOTS_URL = "https://panel.hydrachat.online/api/public/bots";
    private static final String PANEL_SPACES_URL = "https://panel.hydrachat.online/api/public/spaces";

    /**
     * Fetch one panel catalog as raw JSON.
     *
     * <p>Every catalog screen shares the device-wide request limit: three
     * screens opening at once must not each open their own connection to the
     * same per-IP rate-limited endpoint.</p>
     *
     * @return the body, or null when the request was skipped or failed
     */
    private String fetchCatalogJson(String url, String tag) {
        com.haligali.messenger.util.RequestGate gate = com.haligali.messenger.util.RequestGate.PANEL;
        if (!gate.acquire(3000)) {
            com.haligali.messenger.util.DiagLog.w("SEARCH", tag + " deferred, device request limit reached");
            return null;
        }
        java.net.HttpURLConnection hc = null;
        try {
            hc = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            hc.setConnectTimeout(8000);
            hc.setReadTimeout(8000);
            hc.setRequestProperty("Accept", "application/json");
            if (hc.getResponseCode() < 200 || hc.getResponseCode() >= 300) return null;
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(hc.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } catch (java.io.IOException e) {
            // The other search tabs keep working without this catalog.
            com.haligali.messenger.util.DiagLog.w("SEARCH", tag + " load failed: " + e);
            return null;
        } finally {
            if (hc != null) hc.disconnect();
            gate.release();
        }
    }

    private void loadBots() {
        new Thread(() -> {
            List<BotRow> res = new ArrayList<>();
            String text = fetchCatalogJson(PANEL_BOTS_URL, "bot catalog");
            if (text != null) {
                try {
                    JSONArray arr = new JSONObject(text).optJSONArray("bots");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o == null) continue;
                            BotRow b = new BotRow();
                            b.name = o.optString("name", "").trim();
                            if (b.name.isEmpty()) continue;
                            // A missing address must not fabricate a local-domain
                            // address in the displayed name; keep it empty instead.
                            b.jid = o.isNull("jid") ? "" : o.optString("jid", "").trim();
                            String rawDisplay = o.isNull("displayName") ? "" : o.optString("displayName", "");
                            if (rawDisplay.trim().isEmpty()) rawDisplay = b.name;
                            b.displayName = Usernames.displayLabel(
                                    rawDisplay == null || rawDisplay.trim().isEmpty()
                                            ? b.name : rawDisplay);
                            if (b.displayName.isEmpty()) b.displayName = Usernames.displayLabel(b.name);
                            b.description = o.isNull("description") ? "" : o.optString("description", "");
                            b.pub = o.optBoolean("public", false);
                            if (!b.pub && !"botfather".equals(b.name) && !"botfather_bot".equals(b.name) && !"support".equals(b.name)) continue;
                            res.add(b);
                        }
                    }
                } catch (org.json.JSONException e) {
                    com.haligali.messenger.util.DiagLog.w("SEARCH", "bot catalog is not valid json: " + e);
                }
            }
            ui.post(() -> { botItems.clear(); botItems.addAll(res); if (currentTab == 2) apply(); });
        }, "gs-bots").start();
    }

    private void loadSpaces() {
        new Thread(() -> {
            List<SpaceRow> res = new ArrayList<>();
            String text = fetchCatalogJson(PANEL_SPACES_URL, "space catalog");
            if (text != null) {
                try {
                    JSONArray arr = new JSONObject(text).optJSONArray("spaces");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject o = arr.optJSONObject(i);
                            if (o == null) continue;
                            SpaceRow s = new SpaceRow();
                            s.slug = o.optString("slug", "");
                            s.name = o.optString("name", s.slug);
                            s.description = o.optString("description", "");
                            if (s.name.isEmpty()) continue;
                            res.add(s);
                        }
                    }
                } catch (org.json.JSONException e) {
                    com.haligali.messenger.util.DiagLog.w("SEARCH", "space catalog is not valid json: " + e);
                }
            }
            ui.post(() -> { spaceItems.clear(); spaceItems.addAll(res); if (currentTab == 4) apply(); });
        }, "gs-spaces").start();
    }

    private void loadUsers(String q) {
        if (q.trim().isEmpty()) {
            userItems.clear();
            if (currentTab == 3) apply();
            return;
        }
        new Thread(() -> {
            List<String> res = new ArrayList<>();
            try {
                res.addAll(XmppManager.get(this).searchUsers(q));
            } catch (Throwable ignored) {}
            ui.post(() -> {
                userItems.clear();
                userItems.addAll(res);
                if (currentTab == 3) apply();
            });
        }, "gs-users").start();
    }

    private void apply() {
        String q = query.trim();
        results.clear();
        switch (currentTab) {
            case 0: // chats
                for (Conversation c : chatItems) {
                    String name = c.title == null ? "" : c.title;
                    String user = com.haligali.messenger.util.Usernames.atName(c.peer);
                    String desc = c.lastMessage == null ? "" : c.lastMessage;
                    if (q.isEmpty() || SearchTokens.matches(q, name, user, SearchTokens.noTags(), desc)) {
                        results.add(c);
                    }
                }
                break;
            case 1: // channels
                for (com.haligali.messenger.model.Channel ch : channelItems) {
                    String name = ch.name == null ? "" : ch.name;
                    String user = com.haligali.messenger.util.Usernames.localpart(ch.jid);
                    String desc = ch.description == null ? "" : ch.description;
                    if (q.isEmpty() || SearchTokens.matches(q, name, user, ch.tags == null ? SearchTokens.noTags() : ch.tags, desc)) {
                        results.add(ch);
                    }
                }
                break;
            case 2: // bots (apps)
                for (BotRow b : botItems) {
                    if (q.isEmpty() || SearchTokens.matches(q, b.displayName, b.name, b.tags, b.description)) {
                        results.add(b);
                    }
                }
                break;
            case 3: // users
                if (!q.isEmpty()) loadUsers(q);
                for (String jid : userItems) {
                    String name = Usernames.displayLabel(XmppManager.displayName(jid));
                    if (q.isEmpty() || name.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))
                            || jid.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))) {
                        results.add(jid);
                    }
                }
                break;
            case 4: // spaces
                for (SpaceRow s : spaceItems) {
                    if (q.isEmpty() || s.name.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))
                            || s.description.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))
                            || s.slug.toLowerCase(Locale.ROOT).contains(q.toLowerCase(Locale.ROOT))) {
                        results.add(s);
                    }
                }
                break;
            case 5: // messages
                if (!q.isEmpty()) {
                    messageItems.clear();
                    String ql = q.toLowerCase(Locale.ROOT);
                    for (Conversation c : chatItems) {
                        try {
                            List<com.haligali.messenger.model.Msg> msgs = ChatStore.messagesFor(c.peer);
                            for (com.haligali.messenger.model.Msg m : msgs) {
                                if (m == null || m.text == null) continue;
                                if (m.text.toLowerCase(Locale.ROOT).contains(ql)) {
                                    messageItems.add(new MsgItem(c.peer, c.title, m.text, m.timestamp, m.id));
                                    if (messageItems.size() >= 50) break;
                                }
                            }
                        } catch (Throwable ignored) {}
                        if (messageItems.size() >= 50) break;
                    }
                } else {
                    messageItems.clear();
                }
                results.addAll(messageItems);
                break;
        }

        if (results.isEmpty()) {
            if (q.isEmpty() && (currentTab == 3 || currentTab == 5)) {
                showStatus(getString(R.string.channel_catalog_empty));
            } else if (q.isEmpty()) {
                // show all handled; if still empty (no data loaded)
                showStatus(channelItems.isEmpty() && botItems.isEmpty() && spaceItems.isEmpty()
                        ? getString(R.string.channel_catalog_empty) : "");
            } else {
                showStatus(getString(R.string.channel_catalog_not_found));
            }
        } else {
            hideStatus();
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void showStatus(String text) {
        if (status == null) return;
        if (text == null || text.isEmpty()) { status.setVisibility(View.GONE); return; }
        if (statusTitle != null) statusTitle.setText(text);
        status.setVisibility(View.VISIBLE);
    }

    private void hideStatus() {
        if (status == null) return;
        status.setVisibility(View.GONE);
    }

    /** Мягкий cross-fade результатов при смене вкладки — контент не «мигает». */
    private void crossFadeList() {
        if (list == null) return;
        list.setAlpha(0f);
        list.animate().alpha(1f).setDuration(200)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    // ---- data rows ----
    static class BotRow {
        String name, jid, displayName, description;
        boolean pub;
        final List<String> tags = new ArrayList<>();
    }
    static class SpaceRow {
        String slug, name, description;
    }
    static class MsgItem {
        String peer, chatName, text, msgId;
        long timestamp;
        MsgItem(String p, String n, String t, long ts, String id) { peer = p; chatName = n; text = t; timestamp = ts; msgId = id; }
    }

    // ---- adapter ----
    private class ResultAdapter extends RecyclerView.Adapter<ResultAdapter.Holder> {
        @Override public int getItemCount() { return results.size(); }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int vt) {
            View v = getLayoutInflater().inflate(R.layout.item_global_search_result, parent, false);
            return new Holder(v);
        }

        @Override public void onBindViewHolder(Holder h, int pos) {
            Object o = results.get(pos);
            if (o instanceof Conversation) {
                Conversation c = (Conversation) o;
                String title = c.title == null || c.title.isEmpty()
                        ? XmppManager.displayName(c.peer) : c.title;
                bindChatLike(h, c.peer, title);
                String preview = c.lastMessage == null ? "" : RichText.toPlain(c.lastMessage).replace('\n', ' ').trim();
                h.subtitle.setText(preview);
                h.subtitle.setVisibility(preview.isEmpty() ? View.GONE : View.VISIBLE);
                h.itemView.setOnClickListener(v -> {
                    Intent i = new Intent(GlobalSearchActivity.this, ChatKitChatActivity.class);
                    i.putExtra(ChatActivity.EXTRA_PEER, c.peer);
                    i.putExtra(ChatActivity.EXTRA_TITLE, title);
                    startActivity(i);
                });
            } else if (o instanceof com.haligali.messenger.model.Channel) {
                com.haligali.messenger.model.Channel ch = (com.haligali.messenger.model.Channel) o;
                String title = ch.name == null || ch.name.isEmpty() ? XmppManager.displayName(ch.jid) : ch.name;
                bindChatLike(h, ch.jid, title);
                if (ch.subscriberCount > 0) {
                    h.subtitle.setText(getResources().getQuantityString(
                            R.plurals.channel_subscribers_count, ch.subscriberCount, ch.subscriberCount));
                    h.subtitle.setVisibility(View.VISIBLE);
                } else {
                    h.subtitle.setText("");
                    h.subtitle.setVisibility(View.GONE);
                }
                h.itemView.setOnClickListener(v -> openChannel(ch));
            } else if (o instanceof BotRow) {
                BotRow b = (BotRow) o;
                String botTitle = Usernames.displayLabel(b.displayName);
                if (botTitle.isEmpty()) botTitle = Usernames.displayLabel(b.name);
                if (botTitle.isEmpty()) botTitle = getString(R.string.user_placeholder);
                final String displayTitle = botTitle;
                bindChatLike(h, b.jid, displayTitle);
                h.subtitle.setText(b.description == null ? "" : b.description);
                h.subtitle.setVisibility(View.VISIBLE);
                h.itemView.setOnClickListener(v -> {
                    Intent i = new Intent(GlobalSearchActivity.this, BotProfileActivity.class);
                    i.putExtra(BotProfileActivity.EXTRA_NAME, b.name);
                    i.putExtra(BotProfileActivity.EXTRA_JID, b.jid);
                    i.putExtra(BotProfileActivity.EXTRA_DISPLAY_NAME, displayTitle);
                    i.putExtra(BotProfileActivity.EXTRA_DESCRIPTION, b.description == null ? "" : b.description);
                    startActivity(i);
                });
            } else if (o instanceof String) {
                String jid = (String) o;
                String name = Usernames.displayLabel(XmppManager.displayName(jid));
                if (name == null || name.isEmpty()) {
                    name = Usernames.displayLabel(Usernames.localpart(jid));
                }
                if (name == null || name.isEmpty()) name = getString(R.string.user_placeholder);
                final String displayTitle = name;
                bindChatLike(h, jid, displayTitle);
                h.subtitle.setText(R.string.user_placeholder);
                h.subtitle.setVisibility(View.VISIBLE);
                h.itemView.setOnClickListener(v -> {
                    Intent i = new Intent(GlobalSearchActivity.this, ProfileActivity.class);
                    i.putExtra(ProfileActivity.EXTRA_JID, jid);
                    i.putExtra(ProfileActivity.EXTRA_TITLE, displayTitle);
                    startActivity(i);
                });
            } else if (o instanceof SpaceRow) {
                SpaceRow s = (SpaceRow) o;
                bindLetter(h, s.name);
                h.title.setText(s.name);
                h.subtitle.setText(s.description == null ? "" : s.description);
                h.subtitle.setVisibility(View.VISIBLE);
                h.itemView.setOnClickListener(v -> {
                    com.haligali.messenger.util.CommunityStore.Community cm =
                            com.haligali.messenger.util.CommunityStore.bySlug(GlobalSearchActivity.this, s.slug);
                    if (cm != null) {
                        startActivity(com.haligali.messenger.ui.CommunityActivity.intent(
                                GlobalSearchActivity.this, cm.id));
                        return;
                    }
                    new Thread(() -> {
                        try {
                            org.json.JSONObject response =
                                    com.haligali.messenger.util.SpaceCloudSync.requestJoin(
                                            getApplicationContext(), s.slug, "");
                            org.json.JSONObject space = response == null ? null : response.optJSONObject("space");
                            boolean pending = response != null && space != null
                                    && (response.optBoolean("pending", false)
                                    || space.optBoolean("pending", false));
                            final com.haligali.messenger.util.CommunityStore.Community joined =
                                    (!pending && space != null)
                                            ? com.haligali.messenger.util.CommunityStore.mergeRemote(
                                                    getApplicationContext(), space) : null;
                            ui.post(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                if (pending) {
                                    Toast.makeText(GlobalSearchActivity.this,
                                            R.string.community_join_requested,
                                            Toast.LENGTH_LONG).show();
                                } else if (joined == null) {
                                    Toast.makeText(GlobalSearchActivity.this,
                                            R.string.community_join_failed,
                                            Toast.LENGTH_LONG).show();
                                } else {
                                    startActivity(com.haligali.messenger.ui.CommunityActivity.intent(
                                            GlobalSearchActivity.this, joined.id));
                                }
                            });
                        } catch (Throwable t) {
                            ui.post(() -> Toast.makeText(GlobalSearchActivity.this,
                                    R.string.community_join_failed, Toast.LENGTH_LONG).show());
                        }
                    }, "gs-space-join").start();
                });
            } else if (o instanceof MsgItem) {
                MsgItem m = (MsgItem) o;
                String name = m.chatName == null || m.chatName.isEmpty()
                        ? XmppManager.displayName(m.peer) : m.chatName;
                bindChatLike(h, m.peer, name);
                h.subtitle.setText(m.text == null ? "" : m.text);
                h.subtitle.setVisibility(View.VISIBLE);
                h.itemView.setOnClickListener(v -> {
                    Intent i = new Intent(GlobalSearchActivity.this, ChatKitChatActivity.class);
                    i.putExtra(ChatActivity.EXTRA_PEER, m.peer);
                    i.putExtra(ChatActivity.EXTRA_TITLE, name);
                    startActivity(i);
                });
            }
        }

        private void bindChatLike(Holder h, String jid, String title) {
            h.title.setText(title == null ? "" : title);
            boolean hasPhoto = false;
            try { hasPhoto = AvatarStore.setImage(h.avatarPhoto, GlobalSearchActivity.this, jid); } catch (Exception ignored) {}
            int sys = hasPhoto ? 0 : AvatarStore.systemBotAvatarRes(jid);
            if (hasPhoto) {
                h.avatarPhoto.setVisibility(View.VISIBLE);
                h.avatar.setVisibility(View.GONE);
            } else if (sys != 0) {
                h.avatarPhoto.setImageResource(sys);
                h.avatarPhoto.setVisibility(View.VISIBLE);
                h.avatar.setVisibility(View.GONE);
            } else {
                h.avatarPhoto.setVisibility(View.GONE);
                String seed = (title == null || title.isEmpty()) ? jid : title;
                if (seed == null || seed.isEmpty()) seed = "?";
                h.avatar.setText(seed.substring(0, 1).toUpperCase(Locale.getDefault()));
                h.avatar.setVisibility(View.VISIBLE);
                if (jid != null && !jid.isEmpty()) {
                    try { XmppManager.get(GlobalSearchActivity.this).fetchAvatar(jid); } catch (Throwable ignored) {}
                }
            }
        }

        private void bindLetter(Holder h, String name) {
            h.avatarPhoto.setVisibility(View.GONE);
            String seed = (name == null || name.isEmpty()) ? "?" : name;
            h.avatar.setText(seed.substring(0, 1).toUpperCase(Locale.getDefault()));
            h.avatar.setVisibility(View.VISIBLE);
        }

        class Holder extends RecyclerView.ViewHolder {
            final TextView avatar, title, subtitle;
            final ImageView avatarPhoto;
            Holder(View v) {
                super(v);
                avatar = v.findViewById(R.id.avatar);
                title = v.findViewById(R.id.title);
                subtitle = v.findViewById(R.id.subtitle);
                avatarPhoto = v.findViewById(R.id.avatarPhoto);
            }
        }
    }

    private void openChannel(com.haligali.messenger.model.Channel ch) {
        String roomJid = ch.jid;
        new Thread(() -> {
            com.haligali.messenger.model.ChatType detectedType =
                    XmppManager.get(this).reconcileRoomType(roomJid);
            ChatStore.ensureThread(roomJid, ch.name == null || ch.name.isEmpty() ? roomJid : ch.name, detectedType);
            ChatStore.setType(roomJid, detectedType);
            ui.post(() -> {
                Intent i = new Intent(this, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, roomJid);
                i.putExtra(ChatActivity.EXTRA_TITLE, ch.name == null || ch.name.isEmpty() ? roomJid : ch.name);
                i.putExtra(ChatKitChatActivity.EXTRA_INVITE_LINK, true);
                startActivity(i);
            });
        }, "gs-open-channel").start();
    }
}
