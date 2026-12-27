package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.FriendsStore;
import com.haligali.messenger.util.Usernames;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Telegram-style member picker for a new group: full-screen searchable friend
 * list with multi-select. Scales to hundreds of friends (local filter, row
 * recycling) — unlike the old modal that rendered every friend inline.
 * Tapping the round arrow forwards the selection to {@link NewGroupActivity}.
 */
public class GroupMembersActivity extends BaseActivity {

    private static final int REQ_CREATE = 77;

    private EditText search;
    private View clearBtn;
    private TextView emptyView;
    private ListView listView;
    private TextView subtitleView;
    private ImageButton nextBtn;

    private final List<String> allFriends = new ArrayList<>();
    private final List<String> filtered = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();
    private final Map<String, Bitmap> avatarCache = new HashMap<>();

    private RowAdapter adapter;
    private float avatarRadiusPx;
    /** Normalized JID shown as the top "Add @username" row for the current query, or null. */
    private String pendingAddJid;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_group_members);

        avatarRadiusPx = 24f * getResources().getDisplayMetrics().density;

        search = findViewById(R.id.search);
        clearBtn = findViewById(R.id.clear);
        emptyView = findViewById(R.id.empty);
        listView = findViewById(R.id.list);
        subtitleView = findViewById(R.id.subtitle);
        nextBtn = findViewById(R.id.next);

        adapter = new RowAdapter();
        listView.setAdapter(adapter);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        if (clearBtn != null) clearBtn.setOnClickListener(v -> {
            search.setText("");
            search.requestFocus();
        });
        nextBtn.setOnClickListener(v -> openGroupInfo());

        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (clearBtn != null) {
                    clearBtn.setVisibility((s != null && s.length() > 0) ? View.VISIBLE : View.GONE);
                }
            }
            @Override public void afterTextChanged(android.text.Editable s) {
                applyFilter(s == null ? "" : s.toString());
            }
        });

        search.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_DONE
                    || actionId == EditorInfo.IME_ACTION_GO
                    || actionId == EditorInfo.IME_ACTION_SEND
                    || enter) {
                String q = search.getText() == null ? "" : search.getText().toString().trim();
                if (!q.isEmpty()) addManualFromQuery();
                return true;
            }
            return false;
        });

        listView.setOnItemClickListener((parent, view, position, id) -> {
            int index = position;
            if (pendingAddJid != null) {
                if (position == 0) {
                    addManualFromQuery();
                    return;
                }
                index = position - 1;
            }
            if (index < 0 || index >= filtered.size()) return;
            String jid = filtered.get(index);
            if (!selected.add(jid)) selected.remove(jid);
            updateHeader();
            adapter.notifyDataSetChanged();
        });

        loadFriends();
        if (savedInstanceState != null) {
            ArrayList<String> savedSelected = savedInstanceState.getStringArrayList(
                    STATE_SELECTED);
            if (savedSelected != null) {
                // Manually invited members are not in FriendsStore, so restore
                // them into the visible list as well as into the selection.
                boolean addedManual = false;
                for (String jid : savedSelected) {
                    if (jid == null || jid.isEmpty()) continue;
                    selected.add(jid);
                    if (!containsJid(allFriends, jid)) {
                        allFriends.add(jid);
                        addedManual = true;
                    }
                }
                if (addedManual) sortFriends();
            }
            String savedQuery = savedInstanceState.getString(STATE_QUERY, "");
            if (!savedQuery.isEmpty()) search.setText(savedQuery);
        }
        applyFilter(search.getText() == null ? "" : search.getText().toString());
        updateHeader();
        search.requestFocus();
    }

    private static final String STATE_SELECTED = "selectedMembers";
    private static final String STATE_QUERY = "searchQuery";

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putStringArrayList(STATE_SELECTED, new ArrayList<>(selected));
        outState.putString(STATE_QUERY,
                search.getText() == null ? "" : search.getText().toString());
    }

    private void loadFriends() {
        try {
            XmppManager xm = XmppManager.get(this);
            String own = xm.ownBareJid();
            for (String jid : FriendsStore.list(this)) {
                if (jid == null || jid.isEmpty()) continue;
                String full = xm.normalizeJid(jid);
                if (full == null || full.isEmpty()) continue;
                if (own != null && full.equalsIgnoreCase(own)) continue;
                // Bots are not group members candidates here (add them from
                // room settings if ever needed) — keep the picker human-only.
                if (Usernames.isBot(full)) continue;
                if (!allFriends.contains(full)) allFriends.add(full);
            }
            sortFriends();
        } catch (Throwable ignored) {}
    }

    private void sortFriends() {
        Collections.sort(allFriends, Comparator.comparing(
                j -> XmppManager.displayName(j).toLowerCase(Locale.getDefault())));
    }

    private boolean containsJid(List<String> list, String jid) {
        if (jid == null) return false;
        for (String existing : list) {
            if (existing != null && existing.equalsIgnoreCase(jid)) return true;
        }
        return false;
    }

    /**
     * Resolve a manually typed invite: "@name", "name" or a full address.
     * Returns the canonical bare JID or null when the input is empty/invalid,
     * belongs to a bot/room, or is our own account.
     */
    private String resolveManualJid(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        while (s.startsWith("@")) s = s.substring(1).trim();
        if (s.isEmpty()) return null;
        String local = Usernames.normalize(s);
        if (local.isEmpty() || !Usernames.isValid(local)) return null;
        XmppManager xm = XmppManager.get(this);
        String jid = xm.normalizeJid(s);
        if (jid == null || jid.isEmpty()) return null;
        if (Usernames.isBotOrRoom(jid)) return null;
        String own = xm.ownBareJid();
        if (own != null && jid.equalsIgnoreCase(own)) return null;
        return jid;
    }

    private void addManualFromQuery() {
        String q = search.getText() == null ? "" : search.getText().toString().trim();
        if (q.isEmpty()) return;
        String jid = resolveManualJid(q);
        if (jid == null) {
            Toast.makeText(this, R.string.group_add_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        if (selected.contains(jid)) {
            Toast.makeText(this, R.string.group_member_already_added, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!containsJid(allFriends, jid)) {
            allFriends.add(jid);
            sortFriends();
        } else {
            for (String existing : allFriends) {
                if (existing.equalsIgnoreCase(jid)) {
                    jid = existing;
                    break;
                }
            }
        }
        selected.add(jid);
        search.setText("");
        applyFilter("");
        updateHeader();
        adapter.notifyDataSetChanged();
    }

    private void applyFilter(String q) {
        String raw = q == null ? "" : q.trim();
        String lower = raw.toLowerCase(Locale.getDefault());
        String needle = Usernames.normalizeQuery(raw);
        String localNeedle = Usernames.normalize(needle);
        filtered.clear();
        for (String jid : allFriends) {
            String title = XmppManager.displayName(jid).toLowerCase(Locale.getDefault());
            String jidLower = jid.toLowerCase(Locale.getDefault());
            String local = Usernames.localpart(jid);
            if (lower.isEmpty()
                    || title.contains(lower)
                    || jidLower.contains(lower)
                    || (!needle.isEmpty()
                            && (title.contains(needle) || local.contains(needle)))
                    || (!localNeedle.isEmpty()
                            && (title.contains(localNeedle) || local.contains(localNeedle)))) {
                filtered.add(jid);
            }
        }
        pendingAddJid = null;
        if (!raw.isEmpty()) {
            String candidate = resolveManualJid(raw);
            if (candidate != null && !containsJid(allFriends, candidate)) {
                pendingAddJid = candidate;
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
        boolean hasRows = !filtered.isEmpty() || pendingAddJid != null;
        if (!hasRows) {
            emptyView.setText(allFriends.isEmpty() && raw.isEmpty()
                    ? R.string.group_empty_friends : R.string.group_empty_search);
            emptyView.setVisibility(View.VISIBLE);
            listView.setVisibility(View.GONE);
        } else {
            emptyView.setVisibility(View.GONE);
            listView.setVisibility(View.VISIBLE);
        }
    }

    private void updateHeader() {
        int n = selected.size();
        if (n > 0) {
            subtitleView.setText(getResources().getQuantityString(
                    R.plurals.group_selected_count, n, n));
            subtitleView.setVisibility(View.VISIBLE);
        } else {
            subtitleView.setVisibility(View.GONE);
        }
        nextBtn.setEnabled(n > 0);
        nextBtn.setAlpha(n > 0 ? 1f : 0.35f);
    }

    private void openGroupInfo() {
        if (selected.isEmpty()) return;
        Intent i = new Intent(this, NewGroupActivity.class);
        i.putStringArrayListExtra(NewGroupActivity.EXTRA_MEMBERS, new ArrayList<>(selected));
        startActivityForResult(i, REQ_CREATE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        // Group created on the next screen: unwind the picker so Back from
        // the new chat lands on the chat list, not back here.
        if (requestCode == REQ_CREATE && resultCode == RESULT_OK) finish();
    }

    private String statusLabel(String st) {
        if (ChatStore.STATUS_ONLINE.equals(st)) return getString(R.string.status_online);
        if (ChatStore.STATUS_AWAY.equals(st)) return getString(R.string.status_away);
        return getString(R.string.status_offline);
    }

    private class RowAdapter extends BaseAdapter {
        @Override public int getCount() {
            return filtered.size() + (pendingAddJid != null ? 1 : 0);
        }
        @Override public Object getItem(int position) {
            if (pendingAddJid != null) {
                if (position == 0) return pendingAddJid;
                return filtered.get(position - 1);
            }
            return filtered.get(position);
        }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null || v.getTag() == null) {
                v = LayoutInflater.from(GroupMembersActivity.this)
                        .inflate(R.layout.item_group_member, parent, false);
                v.setTag("member");
            }
            boolean addRow = pendingAddJid != null && position == 0;
            int index = addRow ? -1 : (pendingAddJid != null ? position - 1 : position);
            String jid = addRow ? pendingAddJid : filtered.get(index);
            String local = Usernames.localpart(jid);
            String title = addRow
                    ? getString(R.string.group_add_member, local)
                    : Usernames.displayLabel(XmppManager.displayName(jid));
            if (title == null || title.isEmpty()) title = local;

            RoundImageView avatar = v.findViewById(R.id.avatar);
            avatar.setCornerRadiusPx(avatarRadiusPx);
            if (!AvatarStore.setImage(avatar, GroupMembersActivity.this, jid)) {
                Bitmap bmp = avatarCache.get(jid);
                if (bmp == null) {
                    bmp = AvatarStore.loadOrInitial(GroupMembersActivity.this, jid,
                            addRow ? local : title);
                    if (avatarCache.size() > 300) avatarCache.clear();
                    avatarCache.put(jid, bmp);
                }
                avatar.setImageBitmap(bmp);
            }

            TextView name = v.findViewById(R.id.name);
            name.setText(title);

            TextView st = v.findViewById(R.id.status);
            ImageView check = v.findViewById(R.id.check);
            if (addRow) {
                String hint = getString(R.string.group_add_member_hint);
                st.setText(hint);
                check.setImageResource(R.drawable.ic_check_circle_off);
                v.setContentDescription(title + ", " + hint);
                return v;
            }
            String statusText = statusLabel(ChatStore.getStatus(jid));
            st.setText(statusText);
            v.setContentDescription(title + ", " + statusText);

            boolean isSelected = selected.contains(jid);
            check.setImageResource(isSelected
                    ? R.drawable.ic_check_circle_on : R.drawable.ic_check_circle_off);
            v.setContentDescription(title + ", " + statusText
                    + (isSelected ? ", " + getString(R.string.group_member_selected) : ""));
            return v;
        }
    }
}
