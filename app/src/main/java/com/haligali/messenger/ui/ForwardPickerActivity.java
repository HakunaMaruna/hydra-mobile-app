package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.FriendsStore;
import com.haligali.messenger.util.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class ForwardPickerActivity extends BaseActivity {
    public static final String EXTRA_PEER = "peer";
    public static final String EXTRA_ID = "id";
    public static final String EXTRA_TEXT = "text";
    public static final String EXTRA_MEDIA_KIND = "mediaKind";
    public static final String EXTRA_MEDIA_LOCAL_PATH = "mediaLocalPath";
    public static final String EXTRA_IMAGE_URI = "imageUri";
    public static final String EXTRA_DURATION_MS = "durationMs";
    public static final String EXTRA_WAVEFORM = "waveform";
    public static final String EXTRA_SOURCE_PEER = "sourcePeer";
    public static final String EXTRA_MEDIA_URL = "mediaUrl";
    public static final String EXTRA_MEDIA_KEY = "mediaKey";
    public static final String EXTRA_MIME = "mime";

    @NonNull public static Intent intent(@NonNull Context ctx, @Nullable Msg msg, @NonNull String sourcePeer) {
        Intent i = new Intent(ctx, ForwardPickerActivity.class);
        if (msg != null) {
            i.putExtra(EXTRA_PEER, msg.peer);
            i.putExtra(EXTRA_ID, msg.id);
            i.putExtra(EXTRA_TEXT, msg.text);
            i.putExtra(EXTRA_MEDIA_KIND, msg.mediaKind);
            i.putExtra(EXTRA_MEDIA_LOCAL_PATH, msg.mediaLocalPath);
            i.putExtra(EXTRA_IMAGE_URI, msg.imageUri);
            i.putExtra(EXTRA_DURATION_MS, msg.durationMs);
            i.putExtra(EXTRA_WAVEFORM, msg.waveform);
            i.putExtra(EXTRA_MEDIA_URL, msg.mediaUrl);
            i.putExtra(EXTRA_MEDIA_KEY, msg.mediaKey);
            i.putExtra(EXTRA_MIME, msg.mime);
        }
        i.putExtra(EXTRA_SOURCE_PEER, sourcePeer);
        return i;
    }

    private Msg msg;
    private String sourcePeer;
    private int tab = 0;
    private TextView chipFav, chipFriends, chipChannels, emptyView;
    private LinearLayout listView;
    private EditText searchView;

    private static class Item {
        final String peer, title;
        Item(String p, String t) { peer = p; title = t; }
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_forward_picker);
        // Favourites is derived from the account localpart; make sure the store
        // is initialised even when this screen starts in a fresh process.
        ChatStore.init(this);
        try {
            String own = XmppManager.get(this).ownBareJid();
            if (own != null && !own.isEmpty()) ChatStore.setOwnLocal(own.split("@")[0]);
        } catch (Exception e) {
            com.haligali.messenger.util.DiagLog.w("FWD", "own bare unavailable: " + e);
        }
        msg = new Msg();
        msg.peer = getIntent().getStringExtra(EXTRA_PEER);
        msg.id = getIntent().getStringExtra(EXTRA_ID);
        msg.text = getIntent().getStringExtra(EXTRA_TEXT);
        msg.mediaKind = getIntent().getStringExtra(EXTRA_MEDIA_KIND);
        msg.mediaLocalPath = getIntent().getStringExtra(EXTRA_MEDIA_LOCAL_PATH);
        msg.imageUri = getIntent().getStringExtra(EXTRA_IMAGE_URI);
        msg.durationMs = getIntent().getLongExtra(EXTRA_DURATION_MS, 0L);
        msg.waveform = getIntent().getStringExtra(EXTRA_WAVEFORM);
        msg.mediaUrl = getIntent().getStringExtra(EXTRA_MEDIA_URL);
        msg.mediaKey = getIntent().getStringExtra(EXTRA_MEDIA_KEY);
        msg.mime = getIntent().getStringExtra(EXTRA_MIME);
        sourcePeer = getIntent().getStringExtra(EXTRA_SOURCE_PEER);

        ImageButton back = findViewById(R.id.back);
        back.setOnClickListener(v -> finish());
        searchView = findViewById(R.id.search);
        chipFav = findViewById(R.id.chipFav);
        chipFriends = findViewById(R.id.chipFriends);
        chipChannels = findViewById(R.id.chipChannels);
        listView = findViewById(R.id.list);
        emptyView = findViewById(R.id.empty);

        chipFav.setOnClickListener(v -> selectTab(0));
        chipFriends.setOnClickListener(v -> selectTab(1));
        chipChannels.setOnClickListener(v -> selectTab(2));
        searchView.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { render(); }
        });
        selectTab(0);
        searchView.requestFocus();
    }

    private void selectTab(int t) {
        tab = t;
        styleChip(chipFav, t == 0);
        styleChip(chipFriends, t == 1);
        styleChip(chipChannels, t == 2);
        render();
    }

    private void styleChip(TextView chip, boolean sel) {
        chip.setSelected(sel);
        chip.setTextColor(ContextCompat.getColor(this,
                sel ? R.color.hg_primary_text : R.color.text_secondary));
    }

    private List<Item> itemsForTab() {
        List<Item> out = new ArrayList<>();
        if (tab == 0) {
            String fav = ChatStore.favoritesPeer();
            if (fav != null && !fav.isEmpty()) out.add(new Item(fav, getString(R.string.favorites_title)));
        } else if (tab == 1) {
            XmppManager xm = null;
            String self = null;
            try { xm = XmppManager.get(this); self = xm.ownBareJid(); } catch (Throwable ignored) {}
            String favPeer = ChatStore.favoritesPeer();
            java.util.LinkedHashMap<String, Item> byJid = new java.util.LinkedHashMap<>();
            for (String jid : FriendsStore.list(this)) {
                if (jid == null || jid.isEmpty()) continue;
                String full = xm != null ? xm.normalizeJid(jid) : jid;
                if (full == null || full.isEmpty()) continue;
                if (com.haligali.messenger.util.Usernames.isBotOrRoom(full)) continue;
                if (self != null && full.equalsIgnoreCase(self)) continue;
                if (favPeer != null && full.equalsIgnoreCase(favPeer)) continue;
                byJid.put(full, new Item(full, com.haligali.messenger.util.Usernames.displayLabel(XmppManager.displayName(full))));
            }
            for (Conversation c : ChatStore.conversations()) {
                if (c == null || c.peer == null) continue;
                if (ChatStore.typeOf(c.peer) != ChatType.DIRECT) continue;
                String full = xm != null ? xm.normalizeJid(c.peer) : c.peer;
                if (full == null || full.isEmpty()) continue;
                if (com.haligali.messenger.util.Usernames.isBotOrRoom(full)) continue;
                if (self != null && full.equalsIgnoreCase(self)) continue;
                if (favPeer != null && full.equalsIgnoreCase(favPeer)) continue;
                String title = (c.title != null && !c.title.trim().isEmpty())
                        ? c.title : XmppManager.displayName(full);
                title = com.haligali.messenger.util.Usernames.displayLabel(title);
                byJid.put(full, new Item(full, title));
            }
            out.addAll(byJid.values());
                } else {
            for (Conversation c : ChatStore.conversations()) {
                if (c == null || c.peer == null) continue;
                if (sourcePeer != null && c.peer.equalsIgnoreCase(sourcePeer)) continue;
                ChatType t = ChatStore.typeOf(c.peer);
                if (t != ChatType.CHANNEL && t != ChatType.GROUP) continue;
                String title = (c.title != null && !c.title.trim().isEmpty())
                        ? c.title : XmppManager.displayName(c.peer);
                out.add(new Item(c.peer, title));
            }
        }
        return out;
    }

    private void render() {
        listView.removeAllViews();
        String q = searchView.getText().toString().trim().toLowerCase(Locale.ROOT);
        int shown = 0;
        for (Item it : itemsForTab()) {
            if (!q.isEmpty()
                    && !it.title.toLowerCase(Locale.ROOT).contains(q)
                    && !it.peer.toLowerCase(Locale.ROOT).contains(q)) continue;
            listView.addView(rowView(it));
            shown++;
        }
        emptyView.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
    }

    private View rowView(Item it) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(10), dp(4), dp(10));
        row.setBackground(ContextCompat.getDrawable(this, R.drawable.tab_ripple));

        TextView av = new TextView(this);
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(ContextCompat.getColor(this, R.color.hg_primary));
        av.setBackground(gd);
        av.setTextColor(ContextCompat.getColor(this, R.color.hg_on_primary));
        av.setTextSize(18);
        com.haligali.messenger.util.FontPrefs.applyStyle(av, android.graphics.Typeface.BOLD);
        av.setGravity(Gravity.CENTER);
        av.setText(it.title != null && !it.title.isEmpty()
                ? it.title.substring(0, 1).toUpperCase(Locale.ROOT) : "?");
        av.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tLp.setMarginStart(dp(12));
        texts.setLayoutParams(tLp);

        TextView name = new TextView(this);
        name.setText(it.title);
        name.setTextSize(16);
        name.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);

        TextView sub = new TextView(this);
        sub.setVisibility(View.GONE);

        texts.addView(name);
        texts.addView(sub);
        row.addView(av);
        row.addView(texts);
        row.setOnClickListener(v -> forwardTo(it.peer));
        return row;
    }

    private void forwardTo(String toPeer) {
        final Msg m = msg;
        new Thread(() -> {
            try {
                XmppManager xmpp = XmppManager.get(this);
                // "Избранное" is both a local chat thread and the star list
                // (FavoritesActivity). Forwarding there must also bookmark the
                // source post, otherwise the Favorites screen stays empty.
                if (ChatStore.isFavoritesPeer(toPeer)
                        || ChatStore.isFavoritesPeer(xmpp.normalizeJid(toPeer))) {
                    boolean ok = saveToFavorites(m);
                    runOnUiThread(() -> {
                        Toast.makeText(this, ok ? R.string.msg_forwarded : R.string.msg_save_failed, Toast.LENGTH_SHORT).show();
                        finish();
                    });
                    return;
                }
                if (m.mediaKind != null) {
                    String local = m.mediaLocalPath != null ? m.mediaLocalPath : m.imageUri;
                    Uri uri = null;
                    if (local != null && !local.isEmpty()) {
                        uri = (local.startsWith("content://") || local.startsWith("file://"))
                                ? Uri.parse(local) : Uri.fromFile(new File(local));
                        // A content:// uri without a read grant is useless for
                        // sendMedia; treat it as missing and use the server copy.
                        if (uri != null && "content".equals(uri.getScheme())) {
                            try (android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r")) {
                                if (pfd == null) uri = null;
                            } catch (Exception unreadable) {
                                uri = null;
                            }
                        }
                    }
                    if (uri == null && m.mediaUrl != null && m.mediaKey != null) {
                        // Media was never downloaded to this device: fetch and
                        // decrypt it first instead of forwarding the caption.
                        File cached = MediaStore.downloadDecrypted(this, m.mediaUrl, m.mediaKey,
                                "fwd_" + m.mediaKind);
                        uri = Uri.fromFile(cached);
                    }
                    if (uri == null) {
                        // No local file and no remote key: forwarding would
                        // send a placeholder caption and falsely mark it as
                        // forwarded, so report failure instead.
                        throw new IllegalStateException("no media for forward");
                    }
                    String caption = "";
                    if (m.text != null
                            && !m.text.startsWith("\uD83D\uDCF7")
                            && !m.text.startsWith("\uD83C\uDFA4")
                            && !m.text.startsWith("\uD83D\uDCCE")) caption = m.text;
                    xmpp.sendMedia(toPeer, uri, m.mediaKind, caption, m.durationMs, m.waveform);
                } else {
                    String text = m.text == null ? "" : m.text;
                    if (!text.isEmpty()) xmpp.sendMessage(toPeer, text);
                }
                xmpp.recordRepost(m.peer, m.id, toPeer);
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.msg_forwarded, Toast.LENGTH_SHORT).show();
                    finish();
                });
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    Toast.makeText(this, R.string.msg_save_failed, Toast.LENGTH_SHORT).show();
                    finish();
                });
            }
        }, "forward-msg").start();
    }

    /**
     * Save a forwarded post to Favorites: bookmark entry for the star list,
     * metadata with the source chat, and a local copy in the favorites thread.
     */
    private boolean saveToFavorites(Msg m) {
        if (m == null) return false;
        String favPeer = ChatStore.favoritesPeer();
        if (favPeer == null || favPeer.isEmpty()) return false;
        ChatStore.ensureThread(favPeer, getString(R.string.favorites_title), ChatType.FAVORITES);
        ChatStore.setType(favPeer, ChatType.FAVORITES);
        String srcPeer = (sourcePeer != null && !sourcePeer.isEmpty()) ? sourcePeer : m.peer;
        String id = (m.id != null && !m.id.isEmpty()) ? m.id : java.util.UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        long ts = m.timestamp > 0 ? m.timestamp : now;
        String title = null;
        if (srcPeer != null && !srcPeer.isEmpty()) {
            title = ChatStore.titleFor(srcPeer);
            if (title == null || title.trim().isEmpty()) title = XmppManager.displayName(srcPeer);
        }
        if (title == null || title.trim().isEmpty()) title = getString(R.string.favorites_title);
        String preview = favoritesPreview(m);
        if (!com.haligali.messenger.util.ChatFolders.isFavorite(this, id)) {
            com.haligali.messenger.util.ChatFolders.toggleFavorite(this, id);
        }
        com.haligali.messenger.util.ChatFolders.saveFavoriteMeta(this, id, srcPeer, title, preview, ts);
        Msg copy = new Msg();
        copy.id = id;
        copy.peer = favPeer;
        copy.outgoing = false;
        copy.text = m.text;
        copy.encrypted = m.encrypted;
        copy.timestamp = now;
        copy.imageUri = m.imageUri;
        copy.status = 2;
        copy.mediaUrl = m.mediaUrl;
        copy.mediaKey = m.mediaKey;
        copy.mime = m.mime;
        copy.fileName = m.fileName;
        copy.durationMs = m.durationMs;
        copy.waveform = m.waveform;
        copy.mediaLocalPath = m.mediaLocalPath;
        copy.mediaKind = m.mediaKind;
        copy.author = m.author;
        ChatStore.addMessage(copy);
        return true;
    }

    private String favoritesPreview(Msg m) {
        if (m == null) return "";
        String label = null;
        if (m.mediaKind != null && !m.mediaKind.isEmpty() && !"text".equals(m.mediaKind)) {
            try { label = MediaStore.displayLabel(m); } catch (Exception e) { label = null; }
            if (label != null && !label.isEmpty()) return label;
        }
        String text = m.text == null ? "" : m.text;
        if (com.haligali.messenger.util.Article.isArticle(text)) {
            return com.haligali.messenger.util.Article.title(text);
        }
        return RichText.toPlain(text).replace("\n", " ");
    }

    private int dp(float v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
