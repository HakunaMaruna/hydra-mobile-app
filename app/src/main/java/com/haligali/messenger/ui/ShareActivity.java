package com.haligali.messenger.ui;

import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.util.AvatarStore;

import java.util.ArrayList;
import java.util.List;
import com.haligali.messenger.util.Str;

public class ShareActivity extends BaseActivity {

    private static final int TYPE_FAVORITE = 0;
    private static final int TYPE_CHAT = 1;
    private static final int TYPE_HEADER = 2;
    private static final int TYPE_CHANNEL = 3;

    private List<Item> items = new ArrayList<>();
    private Payload payload;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try { ChatStore.init(this); } catch (Throwable ignored) {}
        Intent incoming = getIntent();
        if (incoming == null) { finish(); return; }
        payload = Payload.from(this, incoming);
        if (payload.isEmpty()) { finish(); return; }
        setContentView(R.layout.activity_share_picker);
        buildItems();
        ListView list = findViewById(R.id.list);
        ShareAdapter adapter = new ShareAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= items.size()) return;
            Item it = items.get(position);
            if (it.type == TYPE_HEADER) return;
            if (it.peer == null || it.peer.trim().isEmpty()) { finish(); return; }
            startChat(it.peer, it.title, payload);
        });
        View cancel = findViewById(R.id.cancel);
        if (cancel != null) cancel.setOnClickListener(v -> finish());
        if (items.isEmpty()) { promptNewChat(payload); }
    }

    private void buildItems() {
        items.clear();
        List<Conversation> conversations;
        try { conversations = ChatStore.conversations(); } catch (Throwable t) { conversations = new ArrayList<>(); }
        if (conversations == null) conversations = new ArrayList<>();
        try { ChatStore.purgeMarketThreads(); } catch (Throwable ignored) {}

        String favPeer = null;
        try { favPeer = ChatStore.favoritesPeer(); } catch (Throwable ignored) {}
        Conversation favConv = null;
        List<Conversation> chats = new ArrayList<>();
        List<Conversation> channels = new ArrayList<>();
        for (Conversation c : conversations) {
            if (c == null || c.peer == null) continue;
            if (ChatStore.isEventsPeer(c.peer)) continue;
            if (favPeer != null && c.peer.equalsIgnoreCase(favPeer)) { favConv = c; continue; }
            if (c.type == ChatType.CHANNEL || ChatStore.isChannel(c.peer)) channels.add(c);
            else chats.add(c);
        }

        if (favConv != null) {
            Item f = new Item();
            f.type = TYPE_FAVORITE;
            f.peer = favConv.peer;
            f.title = Str.get(R.string.share_favorites);
            f.conv = favConv;
            items.add(f);
        }

        for (Conversation c : chats) {
            Item it = new Item();
            it.type = TYPE_CHAT;
            it.peer = c.peer;
            it.title = c.title;
            it.conv = c;
            items.add(it);
        }

        if (!channels.isEmpty()) {
            Item header = new Item();
            header.type = TYPE_HEADER;
            header.title = Str.get(R.string.share_channels);
            items.add(header);
            for (Conversation c : channels) {
                Item it = new Item();
                it.type = TYPE_CHANNEL;
                it.peer = c.peer;
                it.title = c.title;
                it.conv = c;
                items.add(it);
            }
        }
    }

    private void promptNewChat(Payload payload) {
        android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("alice@localhost");
        input.setSingleLine(true);
        androidx.appcompat.app.AlertDialog.Builder builder = com.haligali.messenger.ui.modal.AppDialogs.builder(this);
        builder.setTitle(Str.get(R.string.share_new_chat));
        builder.setView(input);
        builder.setPositiveButton(android.R.string.ok, (d, w) -> {
            String peer = input.getText() == null ? "" : input.getText().toString().trim();
            if (peer.isEmpty()) { finish(); return; }
            startChat(peer, peer, payload);
        });
        builder.setNegativeButton(android.R.string.cancel, (d, w) -> finish());
        builder.setOnCancelListener(d -> finish());
        builder.show();
    }

    private void startChat(String peer, String title, Payload payload) {
        Intent i = new Intent(this, ChatKitChatActivity.class);
        i.putExtra(ChatKitChatActivity.EXTRA_PEER, peer);
        if (!TextUtils.isEmpty(title)) i.putExtra(ChatKitChatActivity.EXTRA_TITLE, title);
        if (!TextUtils.isEmpty(payload.text)) i.putExtra(ChatKitChatActivity.EXTRA_SHARE_TEXT, payload.text);
        if (!payload.streams.isEmpty()) i.putStringArrayListExtra(ChatKitChatActivity.EXTRA_SHARE_STREAMS, payload.streams);
        if (!TextUtils.isEmpty(payload.type)) i.putExtra(ChatKitChatActivity.EXTRA_SHARE_TYPE, payload.type);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(i);
        finish();
    }

    private void grantRead(Uri uri) {
        if (uri == null) return;
        try {
            ContentResolver resolver = getContentResolver();
            if (ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                grantUriPermission(getPackageName(), uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
        } catch (Throwable ignored) {}
    }

    private static class Item {
        int type;
        String peer;
        String title;
        Conversation conv;
    }

    private class ShareAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Item it = items.get(position);
            if (it.type == TYPE_HEADER) {
                if (convertView == null) convertView = LayoutInflater.from(ShareActivity.this).inflate(R.layout.item_chat, parent, false);
                TextView title = convertView.findViewById(R.id.title);
                title.setText(it.title);
                // hide other views
                View avatar = convertView.findViewById(R.id.avatar);
                if (avatar != null) avatar.setVisibility(View.GONE);
                ImageView photo = convertView.findViewById(R.id.avatarPhoto);
                if (photo != null) photo.setVisibility(View.GONE);
                TextView preview = convertView.findViewById(R.id.preview);
                if (preview != null) preview.setVisibility(View.GONE);
                TextView time = convertView.findViewById(R.id.time);
                if (time != null) time.setVisibility(View.GONE);
                return convertView;
            }
            if (convertView == null) convertView = LayoutInflater.from(ShareActivity.this).inflate(R.layout.item_chat, parent, false);
            TextView titleView = convertView.findViewById(R.id.title);
            ImageView photo = convertView.findViewById(R.id.avatarPhoto);
            TextView avatar = convertView.findViewById(R.id.avatar);
            String title = it.title;
            if (TextUtils.isEmpty(title) && it.conv != null) title = it.conv.title;
            if (TextUtils.isEmpty(title)) title = XmppManager.displayName(it.peer);
            if (TextUtils.isEmpty(title)) title = it.peer;
            titleView.setText(XmppManager.displayName(title.isEmpty() ? it.peer : title));
            // avatar photo
            if (photo != null && avatar != null) {
                if (it.type == TYPE_FAVORITE) {
                    photo.setImageResource(R.drawable.ic_star);
                    photo.setVisibility(View.VISIBLE);
                    avatar.setVisibility(View.GONE);
                } else {
                    boolean hasPhoto = AvatarStore.setImage(photo, ShareActivity.this, it.peer);
                    if (hasPhoto) {
                        photo.setVisibility(View.VISIBLE);
                        avatar.setVisibility(View.GONE);
                    } else {
                        photo.setVisibility(View.GONE);
                        avatar.setVisibility(View.VISIBLE);
                        String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase();
                        avatar.setText(letter);
                    }
                }
            }
            TextView preview = convertView.findViewById(R.id.preview);
            if (preview != null) preview.setVisibility(View.GONE);
            TextView time = convertView.findViewById(R.id.time);
            if (time != null) time.setVisibility(View.GONE);
            return convertView;
        }
    }

    private static final class Payload {
        private static final int MAX_TEXT_CHARS = 32_000;
        private static final long MAX_STREAM_BYTES = 100L * 1024L * 1024L;
        String text = "";
        String type = "";
        final ArrayList<String> streams = new ArrayList<>();

        boolean isEmpty() { return (text == null || text.trim().isEmpty()) && streams.isEmpty(); }

        static Payload from(ShareActivity activity, Intent intent) {
            Payload p = new Payload();
            String action = intent.getAction();
            p.type = intent.getType() == null ? "" : intent.getType();
            CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (shared == null) shared = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT);
            if (shared != null) p.text = shared.toString();
            if (p.text.trim().isEmpty() && intent.getCharSequenceExtra(Intent.EXTRA_HTML_TEXT) != null) {
                p.text = intent.getCharSequenceExtra(Intent.EXTRA_HTML_TEXT).toString();
            }
            // Внешний отправитель может прислать мегабайтный текст: ограничиваем,
            // чтобы не раздувать Intent и не вешать композер чата.
            if (p.text.length() > MAX_TEXT_CHARS) p.text = p.text.substring(0, MAX_TEXT_CHARS);

            if (Intent.ACTION_SEND.equals(action)) {
                Uri uri = extraStream(intent);
                addStream(activity, p, uri);
            } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
                ArrayList<Uri> uris = extraStreams(intent);
                if (uris != null) {
                    int n = Math.min(10, uris.size());
                    for (int i = 0; i < n; i++) addStream(activity, p, uris.get(i));
                }
            }
            return p;
        }

        @SuppressWarnings("deprecation")
        private static Uri extraStream(Intent intent) {
            try { return intent.getParcelableExtra(Intent.EXTRA_STREAM); } catch (Throwable t) { return null; }
        }

        @SuppressWarnings({"deprecation", "unchecked"})
        private static ArrayList<Uri> extraStreams(Intent intent) {
            try { return intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM); } catch (Throwable t) { return null; }
        }

        private static void addStream(ShareActivity activity, Payload p, Uri uri) {
            if (uri == null) return;
            // Принимаем только content:// — так система сама выдаёт временный grant
            // на чтение и отправитель не может подсунуть произвольный file-путь.
            if (!ContentResolver.SCHEME_CONTENT.equalsIgnoreCase(uri.getScheme())) return;
            String s = uri.toString();
            if (s.isEmpty()) return;
            long size = -1L;
            try (android.database.Cursor c = activity.getContentResolver()
                    .query(uri, new String[]{android.provider.OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) size = c.getLong(0);
            } catch (Exception ignored) {}
            if (size > MAX_STREAM_BYTES) return;
            p.streams.add(s);
            activity.grantRead(uri);
        }
    }
}
