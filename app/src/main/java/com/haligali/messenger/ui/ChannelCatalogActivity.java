package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.EditorInfo;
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
import com.haligali.messenger.ui.ChatActivity;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Channel;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.DeletedChatsStore;
import com.haligali.messenger.util.SearchTokens;
import com.haligali.messenger.util.Usernames;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ChannelCatalogActivity extends BaseActivity {

    private EditText search;
    private View clearBtn;
    private ProgressBar progress;
    private TextView status;
    private ListView list;

    /** Catalog rows rendered per page (5.1.3). The rest loads on scroll. */
    private static final int PAGE_SIZE = 30;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Channel> all = new ArrayList<>();
    /** Rows that pass the current search, before paging. */
    private final List<Channel> filtered = new ArrayList<>();
    private final List<Channel> shown = new ArrayList<>();
    private ChannelAdapter adapter;
    /** Reactive store subscription (2.2.3); closed in onPause/onStop. */
    private AutoCloseable storeObserver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_channel_catalog);

        search = findViewById(R.id.search);
        clearBtn = findViewById(R.id.clear);
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        list = findViewById(R.id.list);

        adapter = new ChannelAdapter();
        list.setAdapter(adapter);

        findViewById(R.id.back).setOnClickListener(v -> finish());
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

        // Load the next page when the user nears the end of the list.
        list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(android.widget.AbsListView v, int state) {}
            @Override public void onScroll(android.widget.AbsListView v, int first, int visible, int total) {
                if (total > 0 && first + visible >= total - 3) appendPage();
            }
        });

        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= shown.size()) return;
            Channel ch = shown.get(position);
            if (ch == null || ch.jid == null) return;
            openChannel(ch);
        });

        search.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                String q = search.getText() == null ? "" : search.getText().toString().trim();
                if (!q.isEmpty()) joinByAddress(q);
                return true;
            }
            return false;
        });

        loadChannels();
    }

    @Override
    protected void onStart() {
        super.onStart();
        closeStoreObserver();
        storeObserver = com.haligali.messenger.data.ChatStoreFlows.observe(this::onStoreChanged);
    }

    @Override
    protected void onStop() {
        super.onStop();
        closeStoreObserver();
    }

    public void onStoreChanged() {
        ui.post(this::refreshAvatars);
    }

    private void refreshAvatars() {
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    /** Prefetch room avatars for catalog items so photos appear without manual scrolling/binding quirks. */
    private void prefetchAvatars() {
        final List<String> jids = new ArrayList<>();
        // Only the rows the user can see now: prefetching every catalog room
        // decoded and downloaded avatars for hundreds of rows at once.
        for (Channel ch : shown) {
            if (ch == null || ch.jid == null) continue;
            if (!jids.contains(ch.jid)) jids.add(ch.jid);
        }
        if (jids.isEmpty()) return;
        new Thread(() -> {
            XmppManager xm = XmppManager.get(this);
            for (String jid : jids) {
                try {
                    // fetchRoomAvatar is throttled internally and refreshes
                    // cached copies when the owner changed the photo.
                    xm.fetchRoomAvatar(jid);
                } catch (Throwable ignored) {}
            }
        }, "catalog-avatar-prefetch").start();
    }

    private void joinByAddress(String addr) {
        String jid = XmppManager.get(this).normalizeJid(addr.trim());
        if (!jid.contains("@conference.")) {
            int at = jid.indexOf('@');
            jid = (at >= 0 ? jid.substring(0, at) : jid) + "@conference.localhost";
        }
        final String roomJid = jid;
        new Thread(() -> {
            try { XmppManager.get(this).joinRoomAsMember(roomJid); } catch (Throwable ignored) {}
            DeletedChatsStore.forget(this, roomJid);
            String name = roomJid;
            int at = name.indexOf('@');
            if (at > 0) name = name.substring(0, at);
            final String finalName = name;
            com.haligali.messenger.model.ChatType storedType = ChatStore.typeOf(roomJid);
            com.haligali.messenger.model.ChatType detectedType =
                    (storedType == com.haligali.messenger.model.ChatType.CHANNEL
                            || storedType == com.haligali.messenger.model.ChatType.GROUP)
                    ? storedType : XmppManager.get(this).detectRoomType(roomJid);
            ChatStore.ensureThread(roomJid, finalName, detectedType);
            ChatStore.setType(roomJid, detectedType);
            ui.post(() -> {
                Intent i = new Intent(this, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, roomJid);
                i.putExtra(ChatActivity.EXTRA_TITLE, finalName);
                i.putExtra(ChatKitChatActivity.EXTRA_INVITE_LINK, true);
                startActivity(i);
            });
        }, "join-channel-by-address").start();
    }

    private void updateClear(CharSequence s) {
        if (clearBtn == null) return;
        clearBtn.setVisibility((s != null && s.length() > 0) ? View.VISIBLE : View.GONE);
    }

    private void loadChannels() {
        progress.setVisibility(View.VISIBLE);
        hideStatus();
        adapter.notifyDataSetChanged();
        final long started = System.currentTimeMillis();
        new Thread(() -> {
            List<Channel> res = new ArrayList<>();
            try { res = XmppManager.get(this).listChannelCatalog(); } catch (Throwable ignored) {}
            final List<Channel> r = res == null ? new ArrayList<>() : res;
            mergePanelTags(r);
            java.util.Collections.sort(r, (a, b) -> {
                if (a == null || b == null) return 0;
                if (b.subscriberCount != a.subscriberCount) return Integer.compare(b.subscriberCount, a.subscriberCount);
                String an = a.name == null ? "" : a.name;
                String bn = b.name == null ? "" : b.name;
                return an.compareToIgnoreCase(bn);
            });
            final long took = System.currentTimeMillis() - started;
            com.haligali.messenger.util.Metrics.catalogOpened(took);
            ui.post(() -> {
                progress.setVisibility(View.GONE);
                all.clear();
                all.addAll(r);
                applyFilter(search.getText() == null ? "" : search.getText().toString());
                prefetchAvatars();
            });
        }, "channel-catalog-load").start();
    }

    /** Merge panel-side room data (tags, subscriber counts) into a local
     *  per-room cache and apply it to the catalog rows. Best-effort: on any
     *  failure the cached/local/XMPP data still applies. */
    private void mergePanelTags(List<Channel> channels) {
        try {
            // Delta sync (?since=) returns only changed rooms. Once the local
            // cache has been seeded this is cheap; before that (fresh install
            // or an upgrade from an older app) do a full fetch so tags and
            // subscriber counts are not lost.
            long since = ChannelSettings.panelCacheSeeded(this)
                    ? ChannelSettings.catalogSince(this) : 0L;
            final String roomsUrl = "https://panel.hydrachat.online/api/public/rooms"
                    + (since > 0L ? "?since=" + since : "");
            String text = com.haligali.messenger.util.RequestGate.PANEL.call(
                    roomsUrl, () -> fetchText(roomsUrl), null);
            if (text == null) {
                applyCachedPanel(channels);
                return;
            }
            org.json.JSONObject root = new org.json.JSONObject(text);
            org.json.JSONArray arr = root.optJSONArray("rooms");
            if (arr == null) {
                applyCachedPanel(channels);
                return;
            }
            long newest = since;
            long serverTime = root.optLong("serverTime", 0L);
            if (serverTime > newest) newest = serverTime;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String roomJid = o.optString("jid", "");
                String version = o.optString("version", "");
                long updatedAt = o.optLong("updatedAt", 0L);
                if (updatedAt > newest) newest = updatedAt;
                if (roomJid.isEmpty()) continue;
                // Apply every returned room: live counters (subscribers) are
                // intentionally excluded from the server version hash, and
                // tags may need to populate an empty local cache even when the
                // version matches a previous run.
                ChannelSettings.setCatalogVersion(this, roomJid, version);
                org.json.JSONArray ta = o.optJSONArray("tags");
                List<String> tags = new ArrayList<>();
                boolean hasTags = ta != null;
                if (ta != null) {
                    for (int t = 0; t < ta.length(); t++) {
                        String tag = SearchTokens.normTag(ta.optString(t, ""));
                        if (!tag.isEmpty() && !tags.contains(tag)) tags.add(tag);
                    }
                }
                boolean hasSubs = o.has("subscribers") && !o.isNull("subscribers");
                int subs = hasSubs ? Math.max(0, o.optInt("subscribers", 0)) : 0;
                ChannelSettings.mergePanelRoom(this, roomJid, tags, hasTags, subs, hasSubs);
            }
            ChannelSettings.setPanelCacheSeeded(this, true);
            ChannelSettings.setCatalogSince(this, newest);
            applyCachedPanel(channels);
        } catch (RuntimeException | org.json.JSONException e) {
            // Panel tags are decoration on top of the XMPP catalog; the list
            // stays usable without them.
            com.haligali.messenger.util.DiagLog.w("CATALOG", "panel tags merge failed: " + e);
            applyCachedPanel(channels);
        }
    }

    /** Overlay the persistent panel cache (tags + subscribers) on every row. */
    private void applyCachedPanel(List<Channel> channels) {
        if (channels == null) return;
        for (Channel ch : channels) {
            if (ch == null || ch.jid == null) continue;
            try {
                List<String> pt = ChannelSettings.panelTags(this, ch.jid);
                if (!pt.isEmpty()) ch.tags = new ArrayList<>(pt);
                int subs = ChannelSettings.panelSubscribers(this, ch.jid);
                if (subs >= 0) ch.subscriberCount = subs;
            } catch (Throwable t) {}
        }
    }

    private static String fetchText(String url) throws Exception {
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            try (java.io.InputStream in = conn.getInputStream();
                 java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > 2 * 1024 * 1024) throw new Exception("rooms too large");
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void applyFilter(String q) {
        shown.clear();
        filtered.clear();
        final java.util.Map<Channel, Integer> scores = new java.util.HashMap<>();
        boolean hasQuery = q != null && !q.trim().isEmpty();
        for (Channel ch : all) {
            if (ch == null) continue;
            String desc = ch.description == null ? "" : ch.description.replaceAll("<[^>]+>", " ");
            List<String> tags = SearchTokens.withExtracted(ch.tags, desc);
            int s = SearchTokens.score(q, ch.name, Usernames.localpart(ch.jid), tags, desc);
            if (s >= 0) {
                filtered.add(ch);
                scores.put(ch, s);
            }
        }
        if (hasQuery && filtered.size() > 1) {
            java.util.Collections.sort(filtered, (a, b) -> {
                int sa = scores.getOrDefault(a, 0);
                int sb = scores.getOrDefault(b, 0);
                if (sa != sb) return Integer.compare(sb, sa);
                if (b.subscriberCount != a.subscriberCount) {
                    return Integer.compare(b.subscriberCount, a.subscriberCount);
                }
                String an = a.name == null ? "" : a.name;
                String bn = b.name == null ? "" : b.name;
                return an.compareToIgnoreCase(bn);
            });
        }
        appendPage();
        if (filtered.isEmpty()) {
            if (all.isEmpty()) showStatus(getString(R.string.channel_catalog_empty));
            else showStatus(getString(R.string.channel_catalog_not_found));
        } else {
            hideStatus();
        }
    }

    /** Append the next page of filtered rows; keeps the first screen light. */
    private void appendPage() {
        if (shown.size() >= filtered.size()) return;
        int end = Math.min(shown.size() + PAGE_SIZE, filtered.size());
        for (int i = shown.size(); i < end; i++) shown.add(filtered.get(i));
        if (adapter != null) adapter.notifyDataSetChanged();
        // A short page may not fill the screen, so the scroll listener would
        // never fire: keep adding pages until the view can scroll.
        if (list != null) list.post(() -> {
            if (shown.size() < filtered.size()
                    && list.getLastVisiblePosition() >= shown.size() - 3) appendPage();
        });
    }

    /** Opens the room preview. Joining happens only from the explicit Join button. */
    private void openChannel(Channel ch) {
        String roomJid = ch.jid;
        new Thread(() -> {
            com.haligali.messenger.model.ChatType storedType = ChatStore.typeOf(roomJid);
            com.haligali.messenger.model.ChatType detectedType =
                    (storedType == com.haligali.messenger.model.ChatType.CHANNEL
                            || storedType == com.haligali.messenger.model.ChatType.GROUP)
                    ? storedType : XmppManager.get(this).detectRoomType(roomJid);
            ChatStore.ensureThread(roomJid, ch.name == null || ch.name.isEmpty() ? roomJid : ch.name,
                    detectedType);
            ChatStore.setType(roomJid, detectedType);
            ui.post(() -> {
                Intent i = new Intent(this, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, roomJid);
                i.putExtra(ChatActivity.EXTRA_TITLE, ch.name == null || ch.name.isEmpty() ? roomJid : ch.name);
                i.putExtra(ChatKitChatActivity.EXTRA_INVITE_LINK, true);
                startActivity(i);
            });
        }, "open-channel").start();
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

    private String formatMembers(int count) {
        if (count < 0) count = 0;
        if (count >= 5000) {
            return (count / 1000) + "k";
        }
        return String.valueOf(count);
    }

    private class ChannelAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Channel ch = shown.get(position);
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(ChannelCatalogActivity.this).inflate(R.layout.item_channel_catalog, parent, false);
            }
            TextView avatar = v.findViewById(R.id.avatar);
            ImageView avatarPhoto = v.findViewById(R.id.avatarPhoto);
            TextView name = v.findViewById(R.id.name);
            TextView visibilityBadge = v.findViewById(R.id.visibilityBadge);
            TextView desc = v.findViewById(R.id.description);
            TextView tagsView = v.findViewById(R.id.tags);
            TextView members = v.findViewById(R.id.members);
            TextView join = v.findViewById(R.id.join);
            if (join != null) {
                // Для подписанных каналов кнопка не нужна: открытие по тапу на строку.
                // Так описание получает больше места (запрос UX каталога).
                if (ch.subscribed) {
                    join.setVisibility(View.GONE);
                    join.setOnClickListener(null);
                } else {
                    join.setVisibility(View.VISIBLE);
                    join.setText(R.string.channel_join);
                    join.setOnClickListener(b -> joinByAddress(ch.jid));
                }
            }

            String title = (ch.name == null || ch.name.isEmpty())
                    ? XmppManager.displayName(ch.jid) : ch.name;
            String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase(Locale.getDefault());
            avatar.setText(letter);
            if (AvatarStore.setImage(avatarPhoto, ChannelCatalogActivity.this, ch.jid)) {
                avatarPhoto.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else {
                avatarPhoto.setVisibility(View.GONE);
                avatar.setVisibility(View.VISIBLE);
                // Trigger background avatar fetch for channels without cached photo.
                try { XmppManager.get(ChannelCatalogActivity.this).fetchRoomAvatar(ch.jid); } catch (Throwable ignored) {}
            }
            name.setText(title);
            com.haligali.messenger.util.ChatVisibility.bind(visibilityBadge,
                    ChannelCatalogActivity.this, ch.jid, ChatStore.typeOf(ch.jid));
            String d = ch.description == null ? "" : ch.description.trim();
            String at = com.haligali.messenger.util.Usernames.atName(ch.jid);
            if (d.isEmpty()) {
                desc.setText(at.isEmpty() ? getString(R.string.channel_description_hint) : at);
            } else {
                String html = d;
                if (html.contains("&lt;")) {
                    html = html.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
                }
                desc.setText((at.isEmpty() ? "" : at + "\n")
                        + android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY));
            }
            desc.setVisibility(View.VISIBLE);
            // Tags live in their own compact block so long descriptions can
            // never push them out of sight.
            List<String> shownTags = new ArrayList<>();
            try { shownTags = SearchTokens.withExtracted(ch.tags, d); } catch (Throwable t) {}
            if (tagsView != null) {
                if (!shownTags.isEmpty()) {
                    tagsView.setText(SearchTokens.displayTags(shownTags));
                    tagsView.setVisibility(View.VISIBLE);
                } else {
                    tagsView.setVisibility(View.GONE);
                }
            }
            int cnt = ch.subscriberCount < 0 ? 0 : ch.subscriberCount;
            members.setText(getResources().getQuantityString(
                    R.plurals.channel_subscribers_count, cnt, cnt));
            members.setVisibility(View.VISIBLE);
            return v;
        }
    }

    private void closeStoreObserver() {
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Throwable ignored) {}
            storeObserver = null;
        }
    }
}
