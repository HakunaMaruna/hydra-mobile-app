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
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.content.pm.PackageManager;
import android.provider.ContactsContract;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.FriendsStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ContactsActivity extends BaseActivity {

    private EditText search;
    private ProgressBar progress;
    private TextView status;
    private ListView list;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String> shown = new ArrayList<>();
    private final List<String> deviceContacts = new ArrayList<>();
    private ContactAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_contacts);

        search = findViewById(R.id.search);
        progress = findViewById(R.id.progress);
        status = findViewById(R.id.status);
        list = findViewById(R.id.list);

        adapter = new ContactAdapter();
        list.setAdapter(adapter);

        findViewById(R.id.back).setOnClickListener(v -> finish());

        findViewById(R.id.invite).setOnClickListener(v -> {
            String own = XmppManager.get(this).ownBareJid();
            String text = getString(R.string.contacts_invite_text,
                    own == null ? "" : own);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_TEXT, text);
            startActivity(Intent.createChooser(i, getString(R.string.contacts_invite)));
        });

        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                load(s == null ? "" : s.toString());
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });

        load("");
    }

    private void loadDeviceContacts() {
        deviceContacts.clear();
        try {
            android.database.Cursor c = getContentResolver().query(
                    ContactsContract.Contacts.CONTENT_URI,
                    new String[]{ContactsContract.Contacts.DISPLAY_NAME_PRIMARY},
                    null, null,
                    ContactsContract.Contacts.DISPLAY_NAME_PRIMARY + " ASC");
            if (c != null) {
                while (c.moveToNext()) {
                    String name = c.getString(0);
                    if (name != null && !name.trim().isEmpty() && !deviceContacts.contains(name.trim()))
                        deviceContacts.add(name.trim());
                }
                c.close();
            }
        } catch (Throwable ignored) {}
    }

    private void load(String q) {
        q = q == null ? "" : q.trim();
        progress.setVisibility(View.VISIBLE);
        hideStatus();
        final String query = q;
        new Thread(() -> {
            List<String> res = new ArrayList<>();
                    try {
                if (query.isEmpty()) {
                    res.addAll(FriendsStore.list(this));
                } else {
                    res.addAll(XmppManager.get(this).searchUsers(query));
                    // Also keep matching friends.
                    for (String f : FriendsStore.list(this)) {
                        String name = XmppManager.displayName(f);
                        if (name.toLowerCase(Locale.getDefault()).contains(query.toLowerCase(Locale.getDefault()))
                                || f.toLowerCase(Locale.getDefault()).contains(query.toLowerCase(Locale.getDefault()))) {
                            if (!res.contains(f)) res.add(f);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            String own = XmppManager.get(this).ownBareJid();
            List<String> filtered = new ArrayList<>();
            for (String jid : res) {
                if (jid == null || jid.trim().isEmpty()) continue;
                if (own != null && jid.equalsIgnoreCase(own)) continue;
                if (!filtered.contains(jid)) filtered.add(jid);
            }
            final List<String> r = filtered;
            ui.post(() -> {
                progress.setVisibility(View.GONE);
                shown.clear();
                shown.addAll(r);
                if (shown.isEmpty()) {
                    showStatus(getString(R.string.contacts_empty));
                } else {
                    hideStatus();
                }
                adapter.notifyDataSetChanged();
            });
        }, "contacts-load").start();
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

    private class ContactAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            String jid = shown.get(position);
            View v = convertView;
            if (v == null) {
                v = LayoutInflater.from(ContactsActivity.this).inflate(R.layout.item_contact, parent, false);
            }
            TextView avatar = v.findViewById(R.id.avatar);
            TextView name = v.findViewById(R.id.name);
            TextView jidView = v.findViewById(R.id.jid);
            TextView action = v.findViewById(R.id.action);

            String titleRaw = XmppManager.displayName(jid);
            final String title = (titleRaw == null || titleRaw.trim().isEmpty()) ? jid : titleRaw;
            avatar.setText(title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase(Locale.getDefault()));
            name.setText(title);
            // Показываем @name, а не сырой JID (внутренний домен не должен светиться).
            String at = com.haligali.messenger.util.Usernames.atName(jid);
            jidView.setText(at.isEmpty() ? title : at);

            boolean friend = FriendsStore.isFriend(ContactsActivity.this, jid);
            boolean outgoing = FriendsStore.hasOutgoing(ContactsActivity.this, jid);
            boolean incoming = FriendsStore.hasIncoming(ContactsActivity.this, jid);

            if (friend) {
                action.setText(R.string.contacts_write);
                action.setEnabled(true);
                action.setOnClickListener(vv -> {
                    Intent i = new Intent(ContactsActivity.this, ChatKitChatActivity.class);
                    i.putExtra(ChatActivity.EXTRA_PEER, jid);
                    i.putExtra(ChatActivity.EXTRA_TITLE, title);
                    startActivity(i);
                });
            } else if (outgoing) {
                action.setText(R.string.contacts_requested);
                action.setEnabled(false);
                action.setOnClickListener(null);
            } else if (incoming) {
                action.setText(R.string.contacts_accept);
                action.setEnabled(true);
                action.setOnClickListener(vv -> {
                    XmppManager.get(ContactsActivity.this).acceptFriend(jid);
                    Toast.makeText(ContactsActivity.this, R.string.friend_accepted, Toast.LENGTH_SHORT).show();
                    adapter.notifyDataSetChanged();
                });
            } else {
                action.setText(R.string.contacts_add);
                action.setEnabled(true);
                action.setOnClickListener(vv -> {
                    XmppManager.get(ContactsActivity.this).requestFriend(jid);
                    Toast.makeText(ContactsActivity.this, R.string.friend_request_sent, Toast.LENGTH_SHORT).show();
                    adapter.notifyDataSetChanged();
                });
            }
            return v;
        }
    }
}