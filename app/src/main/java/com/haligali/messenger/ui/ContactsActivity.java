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
    public static final String EXTRA_PHONE_SYNC = "phone_sync";

    private EditText search;
    private ProgressBar progress;
    private TextView status;
    private ListView list;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String> shown = new ArrayList<>();
    private final List<String> deviceContacts = new ArrayList<>();
    private ContactAdapter adapter;
    private boolean phoneSyncMode = false;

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
                if (phoneSyncMode) { filterShown(s == null ? "" : s.toString()); return; }
                load(s == null ? "" : s.toString());
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });

        phoneSyncMode = getIntent().getBooleanExtra(EXTRA_PHONE_SYNC, false);
        if (phoneSyncMode) {
            startPhoneSync();
        } else {
            load("");
        }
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
                if (com.haligali.messenger.util.Usernames.isBotOrRoom(jid)) continue;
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

    private static final int REQ_READ_CONTACTS = 7201;
    private final List<String> allMatches = new ArrayList<>();

    private void startPhoneSync() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_CONTACTS)
                != PackageManager.PERMISSION_GRANTED) {
            showStatus(getString(R.string.contacts_sync_permission));
            requestPermissions(new String[]{android.Manifest.permission.READ_CONTACTS}, REQ_READ_CONTACTS);
            return;
        }
        runPhoneSync();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_READ_CONTACTS) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                runPhoneSync();
            } else {
                progress.setVisibility(View.GONE);
                showStatus(getString(R.string.contacts_sync_permission));
            }
        }
    }

    private void runPhoneSync() {
        final String own = XmppManager.get(this).ownBareJid();
        final String phone = com.haligali.messenger.util.ProfilePrefs.phone(this);
        if (phone == null || phone.trim().isEmpty()) {
            showStatus(getString(R.string.contacts_sync_no_phone));
            return;
        }
        if (!com.haligali.messenger.util.ProfilePrefs.isPhoneDiscoveryEnabled(this)) {
            // User came here manually; keep it explicit but allow one-shot sync only when enabled.
            showStatus(getString(R.string.contacts_sync_off));
            return;
        }
        progress.setVisibility(View.VISIBLE);
        showStatus(getString(R.string.contacts_sync_in_progress));
        new Thread(() -> {
            try {
                final java.util.List<com.haligali.messenger.util.PhoneContactsMatcher.Match> matches =
                        com.haligali.messenger.util.PhoneContactsMatcher.syncAndMatch(this, own, phone);
                final List<String> jids = new ArrayList<>();
                for (com.haligali.messenger.util.PhoneContactsMatcher.Match m : matches) {
                    if (m == null || m.jid == null || m.jid.isEmpty()) continue;
                    if (com.haligali.messenger.util.Usernames.isBotOrRoom(m.jid)) continue;
                    if (!jids.contains(m.jid)) jids.add(m.jid);
                }
                ui.post(() -> {
                    progress.setVisibility(View.GONE);
                    allMatches.clear();
                    allMatches.addAll(jids);
                    shown.clear();
                    shown.addAll(jids);
                    adapter.notifyDataSetChanged();
                    if (jids.isEmpty()) {
                        showStatus(getString(R.string.contacts_sync_empty) + "\n\n" + getString(R.string.contacts_sync_footer));
                    } else {
                        showStatus(getString(R.string.contacts_sync_done, jids.size()) + "\n" + getString(R.string.contacts_sync_footer));
                    }
                });
            } catch (SecurityException se) {
                ui.post(() -> {
                    progress.setVisibility(View.GONE);
                    showStatus(getString(R.string.contacts_sync_permission));
                });
            } catch (Throwable t) {
                ui.post(() -> {
                    progress.setVisibility(View.GONE);
                    showStatus(getString(R.string.contacts_sync_error) + "\n\n" + getString(R.string.contacts_sync_footer));
                });
            }
        }, "phonebook-sync").start();
    }

    private void filterShown(String q) {
        String query = q == null ? "" : q.trim().toLowerCase(Locale.getDefault());
        shown.clear();
        if (query.isEmpty()) {
            shown.addAll(allMatches);
        } else {
            for (String jid : allMatches) {
                String name = XmppManager.displayName(jid);
                String hay = ((name == null ? "" : name) + " " + jid).toLowerCase(Locale.getDefault());
                if (hay.contains(query)) shown.add(jid);
            }
        }
        adapter.notifyDataSetChanged();
        if (shown.isEmpty()) {
            showStatus(query.isEmpty()
                    ? getString(R.string.contacts_sync_empty) + "\n\n" + getString(R.string.contacts_sync_footer)
                    : getString(R.string.contacts_empty));
        } else {
            hideStatus();
        }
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

            String titleRaw = com.haligali.messenger.util.Usernames.displayLabel(XmppManager.displayName(jid));
            final String title = titleRaw.isEmpty()
                    ? com.haligali.messenger.util.Usernames.localpart(jid) : titleRaw;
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