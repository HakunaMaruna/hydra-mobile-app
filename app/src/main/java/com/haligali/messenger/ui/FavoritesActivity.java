package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.ChatFolders;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** "Избранное": saved messages with a jump back to the source chat. */
public class FavoritesActivity extends BaseActivity {

    private static final class Bookmark {
        String msgId;
        String peer;
        String title;
        String preview;
        long ts;
    }

    private final List<Bookmark> items = new ArrayList<>();
    private BookAdapter adapter;
    private View emptyView;
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("dd.MM, HH:mm", Locale.getDefault());

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChatStore.init(this);
        setContentView(R.layout.activity_favorites);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        emptyView = findViewById(R.id.favoritesEmpty);
        if (emptyView != null) {
            ImageView icon = emptyView.findViewById(R.id.emptyStateIcon);
            TextView title = emptyView.findViewById(R.id.emptyStateTitle);
            TextView subtitle = emptyView.findViewById(R.id.emptyStateSubtitle);
            if (icon != null) icon.setImageResource(R.drawable.ic_star);
            if (title != null) title.setText(R.string.favorites_empty);
            if (subtitle != null) {
                subtitle.setText(R.string.favorites_hint);
                subtitle.setVisibility(View.VISIBLE);
            }
        }
        ListView list = findViewById(R.id.favoritesList);
        adapter = new BookAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> open(items.get(position)));
        rerender();
    }

    @Override protected void onResume() {
        super.onResume();
        rerender();
    }

    private void rerender() {
        items.clear();
        for (String msgId : ChatFolders.favoriteIds(this)) {
            Bookmark b = resolve(msgId);
            if (b != null) items.add(b);
        }
        emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    /** Builds a row from saved metadata; falls back to scanning chats for old favorites. */
    private Bookmark resolve(String msgId) {
        if (msgId == null || msgId.isEmpty()) return null;
        Bookmark b = new Bookmark();
        b.msgId = msgId;
        String[] meta = ChatFolders.favoriteMeta(this, msgId);
        if (meta != null) {
            b.peer = meta[0];
            b.title = meta[1];
            b.preview = meta[2];
            try { b.ts = Long.parseLong(meta[3]); } catch (Throwable ignored) {}
        }
        if (b.peer != null && !b.peer.isEmpty()) return b;

        // Old favorite without metadata: find the original message in any chat.
        try {
            for (Conversation c : ChatStore.conversations()) {
                if (ChatStore.isFavoritesPeer(c.peer)) continue;
                for (Msg m : ChatStore.messagesFor(c.peer)) {
                    if (m != null && msgId.equals(m.id)) {
                        b.peer = c.peer;
                        b.title = ChatStore.titleFor(c.peer);
                        if (b.title == null || b.title.isEmpty()) b.title = XmppManager.displayName(c.peer);
                        b.preview = previewOf(m);
                        b.ts = m.timestamp;
                        return b;
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Source chat is gone: still show the copy kept in the favorites thread.
        try {
            String favPeer = ChatStore.favoritesPeer();
            for (Msg m : ChatStore.messagesFor(favPeer)) {
                if (m != null && msgId.equals(m.id)) {
                    b.peer = favPeer;
                    b.title = getString(R.string.favorites_title);
                    b.preview = previewOf(m);
                    b.ts = m.timestamp;
                    return b;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private String previewOf(Msg m) {
        if (m == null) return "";
        if (m.deletedForAll) return getString(R.string.favorites_message_deleted);
        if (m.mediaKind != null && !"text".equals(m.mediaKind) && !m.mediaKind.isEmpty()) {
            String label = null;
            try { label = com.haligali.messenger.util.MediaStore.displayLabel(m); } catch (Throwable ignored) {}
            if (label != null && !label.isEmpty()) return label;
        }
        if (m.text != null && !m.text.isEmpty()) return RichText.toPlain(m.text).replace("\n", " ");
        return getString(R.string.favorite_message);
    }

    private String fmtTime(long ts) {
        if (ts <= 0) return "";
        java.util.Calendar now = java.util.Calendar.getInstance();
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        boolean sameDay = now.get(java.util.Calendar.YEAR) == c.get(java.util.Calendar.YEAR)
                && now.get(java.util.Calendar.DAY_OF_YEAR) == c.get(java.util.Calendar.DAY_OF_YEAR);
        return sameDay ? timeFmt.format(new Date(ts)) : dateFmt.format(new Date(ts));
    }

    private void open(Bookmark b) {
        if (b == null || b.peer == null || b.peer.isEmpty()) return;
        String title = b.title;
        if (title == null || title.isEmpty()) title = XmppManager.displayName(b.peer);
        Intent i = new Intent(this, ChatKitChatActivity.class);
        i.putExtra(ChatKitChatActivity.EXTRA_PEER, b.peer);
        i.putExtra(ChatKitChatActivity.EXTRA_TITLE, title);
        if (b.msgId != null && !b.msgId.isEmpty()) {
            i.putExtra(ChatKitChatActivity.EXTRA_FOCUS_ID, b.msgId);
        }
        startActivity(i);
    }

    private void remove(Bookmark b) {
        if (b == null) return;
        try {
            if (ChatFolders.isFavorite(this, b.msgId)) ChatFolders.toggleFavorite(this, b.msgId);
            ChatFolders.removeFavoriteMeta(this, b.msgId);
            ChatStore.deleteMessageLocal(ChatStore.favoritesPeer(), b.msgId);
        } catch (Throwable ignored) {}
        Toast.makeText(this, R.string.msg_fav_removed, Toast.LENGTH_SHORT).show();
        rerender();
    }

    private final class BookAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.item_bookmark, parent, false);
            }
            final Bookmark b = items.get(position);
            TextView title = v.findViewById(R.id.bookmarkTitle);
            TextView time = v.findViewById(R.id.bookmarkTime);
            TextView preview = v.findViewById(R.id.bookmarkPreview);
            ImageButton removeBtn = v.findViewById(R.id.bookmarkRemove);
            title.setText(b.title == null ? "" : b.title);
            time.setText(fmtTime(b.ts));
            preview.setText(b.preview == null ? "" : b.preview);
            removeBtn.setOnClickListener(x -> remove(b));
            return v;
        }
    }
}
