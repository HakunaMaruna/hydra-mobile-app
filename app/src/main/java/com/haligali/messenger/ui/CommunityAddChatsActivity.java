package com.haligali.messenger.ui;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.CommunityStore;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen picker for a space: search over all chats, tick the ones to add
 * with round checkboxes, then press "Add to space". Replaces the old modal
 * list, which could not scroll or search well.
 */
public class CommunityAddChatsActivity extends BaseActivity {

    private static final String EXTRA_ID = "communityId";
    private static final String STATE_SELECTED = "selectedChats";
    private static final String STATE_QUERY = "searchQuery";

    private String communityId;
    private EditText search;
    private View clearBtn;
    private TextView empty;
    private TextView subtitle;
    private TextView addButton;
    private ListView list;
    private Adapter adapter;

    private final List<Conversation> all = new ArrayList<>();
    private final List<Conversation> filtered = new ArrayList<>();
    private final Set<String> selected = new LinkedHashSet<>();

    @NonNull public static Intent intent(@NonNull Context ctx, @NonNull String communityId) {
        Intent i = new Intent(ctx, CommunityAddChatsActivity.class);
        i.putExtra(EXTRA_ID, communityId);
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_community_add);

        communityId = getIntent().getStringExtra(EXTRA_ID);
        if (communityId == null) { finish(); return; }

        search = findViewById(R.id.search);
        clearBtn = findViewById(R.id.clear);
        empty = findViewById(R.id.empty);
        subtitle = findViewById(R.id.subtitle);
        addButton = findViewById(R.id.addSelected);
        list = findViewById(R.id.list);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        if (clearBtn != null) clearBtn.setOnClickListener(v -> {
            search.setText("");
            search.requestFocus();
        });
        addButton.setOnClickListener(v -> addSelected());

        adapter = new Adapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= filtered.size()) return;
            String peer = filtered.get(position).peer;
            if (!selected.add(peer)) selected.remove(peer);
            updateHeader();
            adapter.notifyDataSetChanged();
        });

        if (savedInstanceState != null) {
            List<String> saved = savedInstanceState.getStringArrayList(STATE_SELECTED);
            if (saved != null) selected.addAll(saved);
            String q = savedInstanceState.getString(STATE_QUERY, "");
            if (!q.isEmpty() && search != null) search.setText(q);
        }

        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                if (clearBtn != null) {
                    clearBtn.setVisibility(s != null && s.length() > 0 ? View.VISIBLE : View.GONE);
                }
            }
            @Override public void afterTextChanged(android.text.Editable s) {
                applyFilter(s == null ? "" : s.toString());
            }
        });

        loadAvailable();
        applyFilter(search.getText() == null ? "" : search.getText().toString());
        updateHeader();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putStringArrayList(STATE_SELECTED, new ArrayList<>(selected));
        outState.putString(STATE_QUERY,
                search == null || search.getText() == null ? "" : search.getText().toString());
    }

    /** Chats that are not in the space yet. */
    private void loadAvailable() {
        all.clear();
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) { finish(); return; }
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null || c.peer.isEmpty()) continue;
            if (cm.peers.contains(c.peer) || cm.localPeers.contains(c.peer)) continue;
            if (c.type == ChatType.FAVORITES || ChatStore.isFavoritesPeer(c.peer)) continue;
            all.add(c);
        }
    }

    private void applyFilter(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.getDefault());
        filtered.clear();
        for (Conversation c : all) {
            String title = c.title == null ? "" : c.title.toLowerCase(Locale.getDefault());
            if (q.isEmpty() || title.contains(q)
                    || c.peer.toLowerCase(Locale.ROOT).contains(q)) {
                filtered.add(c);
            }
        }
        adapter.notifyDataSetChanged();
        if (filtered.isEmpty()) {
            empty.setText(all.isEmpty()
                    ? R.string.community_no_chats : R.string.community_add_empty_search);
            empty.setVisibility(View.VISIBLE);
            list.setVisibility(View.GONE);
        } else {
            empty.setVisibility(View.GONE);
            list.setVisibility(View.VISIBLE);
        }
    }

    private void updateHeader() {
        int n = selected.size();
        if (n > 0) {
            subtitle.setText(getResources().getQuantityString(
                    R.plurals.community_add_selected_count, n, n));
            subtitle.setVisibility(View.VISIBLE);
        } else {
            subtitle.setVisibility(View.GONE);
        }
        addButton.setText(n > 0
                ? getString(R.string.community_add_selected_n, n)
                : getString(R.string.community_add_selected));
        addButton.setAlpha(n > 0 ? 1f : 0.45f);
    }

    private void addSelected() {
        if (selected.isEmpty()) {
            Toast.makeText(this, R.string.community_add_pick_first, Toast.LENGTH_SHORT).show();
            return;
        }
        for (String peer : selected) CommunityStore.addPeer(this, communityId, peer);
        Toast.makeText(this, getString(R.string.community_added, selected.size()),
                Toast.LENGTH_SHORT).show();
        finish();
    }

    private String displayTitle(Conversation c) {
        String raw = c.title == null || c.title.isEmpty() ? c.peer : c.title;
        String text = XmppManager.displayName(raw);
        if (!c.isShop && c.type != ChatType.FAVORITES
                && !com.haligali.messenger.data.ChatStore.isBridgePeer(c.peer)) {
            String at = com.haligali.messenger.util.Usernames.atName(c.peer);
            if (!at.isEmpty()) text = at;
        }
        return text;
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return filtered.size(); }
        @Override public Object getItem(int position) { return filtered.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) row = LayoutInflater.from(CommunityAddChatsActivity.this)
                    .inflate(R.layout.item_pick_chat, parent, false);
            Conversation c = filtered.get(position);

            TextView avatar = row.findViewById(R.id.avatar);
            ImageView photo = row.findViewById(R.id.avatarPhoto);
            TextView title = row.findViewById(R.id.title);
            TextView preview = row.findViewById(R.id.preview);
            ImageView check = row.findViewById(R.id.check);

            String name = displayTitle(c);
            title.setText(name);

            Bitmap bmp = AvatarStore.load(CommunityAddChatsActivity.this, c.peer);
            int sys = AvatarStore.systemBotAvatarRes(c.peer);
            if (bmp != null) {
                photo.setImageBitmap(bmp);
                photo.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else if (sys != 0) {
                photo.setImageResource(sys);
                photo.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else {
                photo.setVisibility(View.GONE);
                String letter = CommunityUi.monogram(name);
                avatar.setText(letter);
                avatar.setTextSize(letter.codePointCount(0, letter.length()) >= 2 ? 13f : 18f);
                avatar.setVisibility(View.VISIBLE);
            }

            String previewText = c.lastMessage == null ? ""
                    : RichText.toPlain(c.lastMessage).replace('\n', ' ').trim();
            preview.setText(previewText);
            preview.setVisibility(previewText.isEmpty() ? View.GONE : View.VISIBLE);

            boolean on = selected.contains(c.peer);
            check.setImageResource(on ? R.drawable.ic_check_circle_on : R.drawable.ic_check_circle_off);
            row.setContentDescription(on ? name + ", " + getString(R.string.group_member_selected) : name);
            return row;
        }
    }
}
