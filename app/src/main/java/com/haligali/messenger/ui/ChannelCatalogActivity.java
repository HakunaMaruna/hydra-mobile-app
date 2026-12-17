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
import android.widget.ImageButton;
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
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.SearchTokens;
import com.haligali.messenger.util.Usernames;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ChannelCatalogActivity extends AppCompatActivity implements ChatStore.StoreListener {

    private EditText search;
    private View clearBtn;
    private ProgressBar progress;
    private TextView status;
    private ListView list;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<Channel> all = new ArrayList<>();
    private final List<Channel> shown = new ArrayList<>();
    private ChannelAdapter adapter;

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
        ChatStore.add(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        ChatStore.remove(this);
    }

    @Override
    public void onStoreChanged() {
        ui.post(this::refreshAvatars);
    }

    private void refreshAvatars() {
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private void joinByAddress(String addr) {
        String jid = XmppManager.get(this).normalizeJid(addr.trim());
        if (!jid.contains("@conference.")) {
            int at = jid.indexOf('@');
            jid = (at >= 0 ? jid.substring(0, at) : jid) + "@conference.localhost";
        }
        final String roomJid = jid;
        new Thread(() -> {
            try { XmppManager.get(this).joinChannel(roomJid); } catch (Throwable ignored) {}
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
            ui.post(() -> {
                progress.setVisibility(View.GONE);
                all.clear();
                all.addAll(r);
                applyFilter(search.getText() == null ? "" : search.getText().toString());
            });
        }, "channel-catalog-load").start();
    }

    /** Merge panel-side room tags (owner-set, server canonical) by room
     *  name. Best-effort: on any failure the local ChannelSettings mirror
     *  populated by listChannelCatalog() still applies. */
    private void mergePanelTags(List<Channel> channels) {
        try {
            String text = fetchText("https://panel.hydrachat.online/api/public/rooms");
            if (text == null) return;
            org.json.JSONArray arr = new org.json.JSONObject(text).optJSONArray("rooms");
            if (arr == null) return;
            java.util.Map<String, List<String>> byName = new java.util.HashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String nm = SearchTokens.fold(o.optString("name", ""));
                if (nm.isEmpty()) {
                    nm = SearchTokens.fold(Usernames.localpart(o.optString("jid", "")));
                }
                org.json.JSONArray ta = o.optJSONArray("tags");
                if (nm.isEmpty() || ta == null) continue;
                List<String> tags = new ArrayList<>();
                for (int t = 0; t < ta.length(); t++) {
                    String tag = SearchTokens.normTag(ta.optString(t, ""));
                    if (!tag.isEmpty() && !tags.contains(tag)) tags.add(tag);
                }
                if (!tags.isEmpty()) byName.put(nm, tags);
            }
            for (Channel ch : channels) {
                if (ch == null || ch.jid == null) continue;
                List<String> pt = byName.get(SearchTokens.fold(Usernames.localpart(ch.jid)));
                if (pt != null && !pt.isEmpty()) ch.tags = new ArrayList<>(pt);
            }
        } catch (Throwable ignored) {}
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
                    if (out.size() + n > 512 * 1024) throw new Exception("rooms too large");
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
        final java.util.Map<Channel, Integer> scores = new java.util.HashMap<>();
        boolean hasQuery = q != null && !q.trim().isEmpty();
        for (Channel ch : all) {
            if (ch == null) continue;
            String desc = ch.description == null ? "" : ch.description.replaceAll("<[^>]+>", " ");
            List<String> tags = SearchTokens.withExtracted(ch.tags, desc);
            int s = SearchTokens.score(q, ch.name, Usernames.localpart(ch.jid), tags, desc);
            if (s >= 0) {
                shown.add(ch);
                scores.put(ch, s);
            }
        }
        if (hasQuery && shown.size() > 1) {
            java.util.Collections.sort(shown, (a, b) -> {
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
        if (shown.isEmpty()) {
            if (all.isEmpty()) showStatus(getString(R.string.channel_catalog_empty));
            else showStatus(getString(R.string.channel_catalog_not_found));
        } else {
            hideStatus();
        }
        adapter.notifyDataSetChanged();
    }

    private void openChannel(Channel ch) {
        String roomJid = ch.jid;
        new Thread(() -> {
            try { XmppManager.get(this).joinChannel(roomJid); } catch (Throwable ignored) {}
            DeletedChatsStore.forget(this, roomJid);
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
            ImageButton privacyToggleBtn = v.findViewById(R.id.privacyToggleBtn);
            TextView desc = v.findViewById(R.id.description);
            TextView members = v.findViewById(R.id.members);

            String title = (ch.name == null || ch.name.isEmpty()) ? ch.jid : ch.name;
            String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase(Locale.getDefault());
            avatar.setText(letter);
            android.graphics.Bitmap bmp = AvatarStore.load(ChannelCatalogActivity.this, ch.jid);
            if (bmp != null) {
                avatarPhoto.setImageBitmap(bmp);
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

            // Privacy toggle button: show only for owner/admin of this channel.
            final String roomJid = ch.jid;
            new Thread(() -> {
                try {
                    List<String> admins = XmppManager.get(ChannelCatalogActivity.this).channelAdmins(roomJid);
                    String own = XmppManager.get(ChannelCatalogActivity.this).ownBareJid();
                    boolean isManager = own != null && admins.stream().anyMatch(a -> a.equalsIgnoreCase(own));
                    runOnUiThread(() -> {
                        if (privacyToggleBtn != null) {
                            privacyToggleBtn.setVisibility(isManager ? View.VISIBLE : View.GONE);
                            if (isManager) {
                                boolean isPrivate = ChannelSettings.inviteOnly(ChannelCatalogActivity.this, roomJid);
                                privacyToggleBtn.setImageResource(isPrivate ? R.drawable.ic_lock : R.drawable.ic_lock_off);
                                privacyToggleBtn.setOnClickListener(btn -> {
                                    boolean newPrivate = !isPrivate;
                                    applyPrivacyQuick(roomJid, newPrivate);
                                });
                            }
                        }
                    });
                } catch (Throwable ignored) {}
            }, "catalog-privacy-check").start();

            String d = ch.description == null ? "" : ch.description.trim();
            String at = com.haligali.messenger.util.Usernames.atName(ch.jid);
            String tagsLine = "";
            try {
                List<String> shownTags = SearchTokens.normalizeTags(ch.tags);
                if (!shownTags.isEmpty()) tagsLine = "\n" + SearchTokens.displayTags(shownTags);
            } catch (Throwable ignored) {}
            if (d.isEmpty()) {
                desc.setText((at.isEmpty() ? getString(R.string.channel_description_hint) : at) + tagsLine);
            } else {
                String html = d;
                if (html.contains("&lt;")) {
                    html = html.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
                }
                desc.setText((at.isEmpty() ? "" : at + "\n")
                        + android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY)
                        + tagsLine);
            }
            desc.setVisibility(View.VISIBLE);
            int cnt = ch.subscriberCount < 0 ? 0 : ch.subscriberCount;
            members.setText(getResources().getQuantityString(
                    R.plurals.channel_subscribers_count, cnt, cnt));
            return v;
        }

        private void applyPrivacyQuick(String roomJid, boolean isPrivate) {
            new Thread(() -> {
                boolean ok = false;
                try { ok = XmppManager.get(ChannelCatalogActivity.this).setChannelPrivate(roomJid, isPrivate); }
                catch (Throwable t) { DiagLog.w("CATALOG", "privacy quick toggle failed: " + t); }
                runOnUiThread(() -> {
                    if (ok) {
                        ChannelSettings.setInviteOnly(ChannelCatalogActivity.this, roomJid, isPrivate);
                        Toast.makeText(ChannelCatalogActivity.this,
                                isPrivate ? R.string.channel_private_on : R.string.channel_private_off,
                                Toast.LENGTH_SHORT).show();
                        // Refresh the badge in the list
                        adapter.notifyDataSetChanged();
                    } else {
                        Toast.makeText(ChannelCatalogActivity.this,
                                R.string.channel_private_failed, Toast.LENGTH_SHORT).show();
                    }
                });
            }, "catalog-privacy-toggle").start();
        }
    }
}
