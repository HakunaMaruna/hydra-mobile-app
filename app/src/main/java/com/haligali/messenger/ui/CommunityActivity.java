package com.haligali.messenger.ui;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.CommunityStore;

import java.util.ArrayList;
import java.util.List;

/** One space: its chats, drawn exactly like the chats tab, plus add/remove. */
public class CommunityActivity extends AppCompatActivity {

    private static final String EXTRA_ID = "communityId";

    private String communityId;
    private ListView list;
    private TextView empty;
    private TextView title;
    private ChatAdapter adapter;
    private final List<Conversation> chats = new ArrayList<>();
    /** Audience sizes for channel/group rows, like in the chats tab. */
    private final java.util.Map<String, Integer> memberCounts = new java.util.HashMap<>();
    private volatile boolean memberCountsFetching;

    public static Intent intent(Context ctx, String communityId) {
        Intent i = new Intent(ctx, CommunityActivity.class);
        i.putExtra(EXTRA_ID, communityId);
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_community);

        communityId = getIntent().getStringExtra(EXTRA_ID);
        if (communityId == null) { finish(); return; }

        findViewById(R.id.back).setOnClickListener(v -> finish());
        title = findViewById(R.id.communityTitle);
        list = findViewById(R.id.communityChats);
        empty = findViewById(R.id.communityEmpty);

        ImageButton add = findViewById(R.id.addChat);
        if (add != null) add.setOnClickListener(v -> showAddPicker());

        adapter = new ChatAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= chats.size()) return;
            Conversation c = chats.get(position);
            Intent open = new Intent(this, ChatKitChatActivity.class);
            open.putExtra(ChatKitChatActivity.EXTRA_PEER, c.peer);
            open.putExtra(ChatKitChatActivity.EXTRA_TITLE,
                    c.title == null || c.title.isEmpty() ? c.peer : c.title);
            startActivity(open);
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= chats.size()) return true;
            Conversation c = chats.get(position);
            com.haligali.messenger.ui.modal.ModalUi.showListPicker(this, list,
                    getString(R.string.community_add_chat), java.util.Collections.singletonList(
                            getString(R.string.community_remove)), which -> {
                                CommunityStore.removePeer(this, communityId, c.peer);
                                Toast.makeText(this, R.string.community_remove, Toast.LENGTH_SHORT).show();
                                refresh();
                            });
            return true;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) { finish(); return; }
        if (title != null) title.setText(cm.name);

        chats.clear();
        for (Conversation c : ChatStore.conversations()) {
            if (cm.peers.contains(c.peer)) chats.add(c);
        }
        // Keep a place for chats that have no conversation row yet.
        for (String peer : cm.peers) {
            boolean known = false;
            for (Conversation c : chats) if (peer.equals(c.peer)) { known = true; break; }
            if (!known) {
                Conversation c = new Conversation(peer, ChatStore.titleFor(peer), "", 0L, false, false);
                chats.add(c);
            }
        }
        ensureMemberCounts();
        adapter.notifyDataSetChanged();
        if (empty != null) empty.setVisibility(chats.isEmpty() ? View.VISIBLE : View.GONE);
    }

    /** Counts channel/group audiences off the UI thread, then redraws rows. */
    private void ensureMemberCounts() {
        if (memberCountsFetching) return;
        final List<String> missing = new ArrayList<>();
        for (Conversation c : chats) {
            if (c == null || c.peer == null) continue;
            if (c.type != com.haligali.messenger.model.ChatType.CHANNEL
                    && c.type != com.haligali.messenger.model.ChatType.GROUP) continue;
            if (!memberCounts.containsKey(c.peer)) missing.add(c.peer);
        }
        if (missing.isEmpty()) return;
        memberCountsFetching = true;
        new Thread(() -> {
            for (String peer : missing) {
                int n = CommunityUi.audienceCount(getApplicationContext(), peer);
                memberCounts.put(peer, n);
            }
            memberCountsFetching = false;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) adapter.notifyDataSetChanged();
            });
        }, "space-member-counts").start();
    }

    private void showAddPicker() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        final List<Conversation> available = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        for (Conversation c : ChatStore.conversations()) {
            if (cm.peers.contains(c.peer)) continue;
            if (c.type == com.haligali.messenger.model.ChatType.FAVORITES
                    || ChatStore.isFavoritesPeer(c.peer)) continue;
            available.add(c);
            labels.add(c.title == null || c.title.isEmpty() ? c.peer : c.title);
        }
        if (available.isEmpty()) {
            Toast.makeText(this, R.string.community_no_chats, Toast.LENGTH_SHORT).show();
            return;
        }
        com.haligali.messenger.ui.modal.ModalUi.showListPicker(this, list,
                getString(R.string.community_add_chat), labels, which -> {
                    if (which < 0 || which >= available.size()) return;
                    CommunityStore.addPeer(this, communityId, available.get(which).peer);
                    refresh();
                });
    }

    private final class ChatAdapter extends BaseAdapter {
        @Override public int getCount() { return chats.size(); }
        @Override public Object getItem(int position) { return chats.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) row = LayoutInflater.from(CommunityActivity.this)
                    .inflate(R.layout.item_chat, parent, false);
            Conversation c = chats.get(position);
            return CommunityUi.bindChatRow(row, c, memberCounts.getOrDefault(c.peer, 0));
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
