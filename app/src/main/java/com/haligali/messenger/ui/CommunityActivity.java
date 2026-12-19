package com.haligali.messenger.ui;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.LinearLayout;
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

/** One community: its chats, with tap-to-open and add/remove. */
public class CommunityActivity extends AppCompatActivity {

    private static final String EXTRA_ID = "communityId";

    private String communityId;
    private ListView list;
    private TextView empty;
    private TextView title;
    private ChatAdapter adapter;
    private final List<Conversation> chats = new ArrayList<>();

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
            CommunityStore.removePeer(this, communityId, c.peer);
            Toast.makeText(this, R.string.community_remove, Toast.LENGTH_SHORT).show();
            refresh();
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
        adapter.notifyDataSetChanged();
        if (empty != null) empty.setVisibility(chats.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showAddPicker() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        final List<Conversation> available = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        for (Conversation c : ChatStore.conversations()) {
            if (cm.peers.contains(c.peer)) continue;
            available.add(c);
            labels.add(c.title == null || c.title.isEmpty() ? c.peer : c.title);
        }
        if (available.isEmpty()) {
            Toast.makeText(this, R.string.community_no_chats, Toast.LENGTH_SHORT).show();
            return;
        }
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.community_add_chat)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    CommunityStore.addPeer(this, communityId, available.get(which).peer);
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private final class ChatAdapter extends BaseAdapter {
        @Override public int getCount() { return chats.size(); }
        @Override public Object getItem(int position) { return chats.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            LinearLayout row = new LinearLayout(CommunityActivity.this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackgroundResource(R.drawable.bg_card);
            int p = dp(14);
            row.setPadding(p, p, p, p);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(6);
            lp.leftMargin = dp(8);
            lp.rightMargin = dp(8);
            row.setLayoutParams(lp);

            Conversation c = chats.get(position);
            TextView name = new TextView(CommunityActivity.this);
            name.setText(c.title == null || c.title.isEmpty() ? c.peer : c.title);
            name.setTextColor(getResources().getColor(R.color.text_primary));
            name.setTextSize(16f);
            name.setTypeface(name.getTypeface(), android.graphics.Typeface.BOLD);
            row.addView(name);

            TextView kind = new TextView(CommunityActivity.this);
            kind.setText(c.type == com.haligali.messenger.model.ChatType.CHANNEL
                    ? R.string.channel_settings : R.string.chat_menu_title);
            kind.setTextColor(getResources().getColor(R.color.text_secondary));
            kind.setTextSize(13f);
            kind.setPadding(0, dp(2), 0, 0);
            row.addView(kind);
            return row;
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
