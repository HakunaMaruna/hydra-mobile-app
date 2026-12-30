package com.haligali.messenger.ui;

import android.content.Intent;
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
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.util.FriendsStore;
import com.haligali.messenger.util.Usernames;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import com.haligali.messenger.util.Str;

public class NewChatActivity extends BaseActivity {

    private static final long DEBOUNCE_MS = 400L;

    private EditText search;
    private View clearBtn;
    private ProgressBar progress;
    private TextView status;
    private ListView list;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Handler debounce = new Handler(Looper.getMainLooper());
    private Runnable pendingSearch;

    private final List<Row> rows = new ArrayList<>();
    private RowAdapter adapter;

    private static class Row {
        static final int TYPE_SECTION = 0;
        static final int TYPE_FRIEND = 1;
        static final int TYPE_GLOBAL = 2;
        int type;
        String jid;
        String title;
        String subtitle;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_new_chat);

        search = findViewById(R.id.search);
        clearBtn = findViewById(R.id.clear);
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        list = findViewById(R.id.list);

        adapter = new RowAdapter();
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
                scheduleSearch(s == null ? "" : s.toString());
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });

        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return;
            Row r = rows.get(position);
            if (r.type == Row.TYPE_SECTION) return;
            if (r.type == Row.TYPE_FRIEND) {
                openChat(r.jid, r.title);
            } else {
                Intent i = new Intent(this, ProfileActivity.class);
                i.putExtra(ProfileActivity.EXTRA_JID, r.jid);
                i.putExtra(ProfileActivity.EXTRA_TITLE, r.title);
                startActivity(i);
            }
        });

        showFriends("");
    }

    private void updateClear(CharSequence s) {
        if (clearBtn == null) return;
        clearBtn.setVisibility((s != null && s.length() > 0) ? View.VISIBLE : View.GONE);
    }

    private void scheduleSearch(String q) {
        if (pendingSearch != null) debounce.removeCallbacks(pendingSearch);
        pendingSearch = () -> performSearch(q.trim());
        debounce.postDelayed(pendingSearch, DEBOUNCE_MS);
    }

    private void performSearch(String q) {
        String lower = q.toLowerCase(Locale.getDefault());
        rows.clear();

        // Friends section.
        List<String> friends = FriendsStore.list(this);
        List<String> filteredFriends = new ArrayList<>();
        for (String jid : friends) {
            // Phonebook hides bots and rooms; the New chat list must match.
            if (Usernames.isBotOrRoom(jid)) continue;
            String name = userLabel(jid);
            if (lower.isEmpty() || name.toLowerCase(Locale.getDefault()).contains(lower)
                    || jid.toLowerCase(Locale.getDefault()).contains(lower)) {
                filteredFriends.add(jid);
            }
        }

        if (!filteredFriends.isEmpty()) {
            Row sec = new Row();
            sec.type = Row.TYPE_SECTION;
            sec.title = Str.get(R.string.newchat_friends);
            rows.add(sec);
            for (String jid : filteredFriends) {
                Row r = new Row();
                r.type = Row.TYPE_FRIEND;
                r.jid = jid;
                r.title = userLabel(jid);
                r.subtitle = statusLabel(ChatStore.getStatus(jid));
                rows.add(r);
            }
        }

        if (lower.isEmpty()) {
            if (friends.isEmpty()) {
                showStatus(Str.get(R.string.newchat_friends_empty));
            } else {
                hideStatus();
            }
            adapter.notifyDataSetChanged();
            return;
        }

        // Global search.
        progress.setVisibility(View.VISIBLE);
        hideStatus();
        adapter.notifyDataSetChanged();

        new Thread(() -> {
            List<String> global = XmppManager.get(this).searchUsers(q);
            // Remove already friends / duplicates.
            List<String> filteredGlobal = new ArrayList<>();
            for (String jid : global) {
                if (FriendsStore.isFriend(this, jid)) continue;
                boolean dup = false;
                for (Row r : rows) if (r.jid != null && r.jid.equalsIgnoreCase(jid)) { dup = true; break; }
                if (dup) continue;
                filteredGlobal.add(jid);
            }
            ui.post(() -> {
                progress.setVisibility(View.GONE);
                if (!filteredGlobal.isEmpty()) {
                    Row sec = new Row();
                    sec.type = Row.TYPE_SECTION;
                    sec.title = Str.get(R.string.newchat_global_search);
                    rows.add(sec);
                    for (String jid : filteredGlobal) {
                        Row r = new Row();
                        r.type = Row.TYPE_GLOBAL;
                        r.jid = jid;
                        r.title = userLabel(jid);
                        r.subtitle = Str.get(R.string.newchat_user_subtitle);
                        rows.add(r);
                    }
                }
                if (filteredFriends.isEmpty() && filteredGlobal.isEmpty()) {
                    // Allow opening a chat by a typed address even when server
                    // search returns nothing; the domain is never shown in UI.
                    String typed = q == null ? "" : q.trim();
                    while (typed.startsWith("@")) typed = typed.substring(1).trim();
                    String addr = typed.isEmpty() ? null : XmppManager.get(this).normalizeJid(typed);
                    if (addr != null && !addr.isEmpty()) {
                        Row direct = new Row();
                        direct.type = Row.TYPE_FRIEND;
                        direct.jid = addr;
                        direct.title = userLabel(addr);
                        direct.subtitle = Str.get(R.string.newchat_open_chat);
                        rows.add(direct);
                        showStatus(Str.get(R.string.newchat_not_found_hint));
                    } else {
                        hideStatus();
                    }
                } else {
                    hideStatus();
                }
                adapter.notifyDataSetChanged();
            });
        }, "new-chat-search").start();
    }

    private void showFriends(String q) {
        performSearch(q);
    }

    /** User-visible label for a peer: never leak the internal local domain. */
    private String userLabel(String jid) {
        String name = Usernames.displayLabel(XmppManager.displayName(jid));
        if (name.isEmpty()) name = Usernames.displayLabel(Usernames.localpart(jid));
        return name;
    }

    private void openChat(String jid, String title) {
        String normalized = XmppManager.get(this).normalizeJid(jid);
        String own = XmppManager.get(this).ownBareJid();
        if (own != null && normalized.equalsIgnoreCase(own)) {
            Toast.makeText(this, R.string.err_self_chat, Toast.LENGTH_SHORT).show();
            return;
        }
        String cleanTitle = Usernames.displayLabel(title);
        if (cleanTitle.isEmpty()) cleanTitle = userLabel(normalized);
        final String threadTitle = cleanTitle;
        new Thread(() -> {
            boolean exists = XmppManager.get(this).userExists(normalized);
            ui.post(() -> {
                if (!exists) {
                    Toast.makeText(this, Str.get(R.string.err_user_not_found), Toast.LENGTH_SHORT).show();
                    return;
                }
                com.haligali.messenger.util.DeletedChatsStore.forget(this, normalized);
                ChatStore.ensureThread(normalized, threadTitle);
                Intent i = new Intent(this, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, normalized);
                i.putExtra(ChatActivity.EXTRA_TITLE, threadTitle);
                startActivity(i);
                finish();
            });
        }, "new-chat-open").start();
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

    private String statusLabel(String st) {
        if (ChatStore.STATUS_ONLINE.equals(st)) return Str.get(R.string.status_online);
        if (ChatStore.STATUS_AWAY.equals(st)) return Str.get(R.string.status_away);
        return Str.get(R.string.status_offline);
    }

    private class RowAdapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row r = rows.get(position);
            if (r.type == Row.TYPE_SECTION) {
                TextView tv = new TextView(NewChatActivity.this);
                tv.setText(r.title);
                tv.setTextColor(getResources().getColor(R.color.text_secondary));
                tv.setTextSize(13f);
                tv.setPadding(dp(12), dp(12), dp(12), dp(4));
                tv.setBackgroundColor(getResources().getColor(R.color.hg_bg));
                return tv;
            }
            View v = convertView;
            if (v == null || v.getTag() == null) {
                v = LayoutInflater.from(NewChatActivity.this).inflate(R.layout.item_new_chat_contact, parent, false);
                v.setTag("contact");
            }
            TextView avatar = v.findViewById(R.id.avatar);
            TextView name = v.findViewById(R.id.name);
            TextView st = v.findViewById(R.id.status);
            String letter = r.title == null || r.title.isEmpty() ? "?" : r.title.substring(0, 1).toUpperCase(Locale.getDefault());
            avatar.setText(letter);
            // Same per-person colours as the chat list, not one green wall.
            com.haligali.messenger.util.AvatarPalette.tint(avatar, NewChatActivity.this,
                    r.jid == null || r.jid.isEmpty() ? r.title : r.jid);
            name.setText(r.title == null ? "" : r.title);
            st.setText(r.subtitle == null ? "" : r.subtitle);
            return v;
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
