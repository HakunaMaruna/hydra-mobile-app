package com.haligali.messenger.ui;

import androidx.appcompat.app.AppCompatActivity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.data.ShopSampleData;
import com.haligali.messenger.model.Msg;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class ChatActivity extends BaseActivity implements XmppManager.XmppListener {

    public static final String EXTRA_PEER = "peer";
    public static final String EXTRA_TITLE = "title";

    private String peer;
    private ListView messages;
    private EditText input;
    private MsgAdapter adapter;
    private XmppManager xmpp;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());
    /** Reactive store subscription (2.2.3); closed in onPause/onStop. */
    private AutoCloseable storeObserver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        com.haligali.messenger.data.ChatStore.init(this);
        setContentView(R.layout.activity_chat);

        peer = getIntent().getStringExtra(EXTRA_PEER);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title == null || title.isEmpty()) title = peer;

        xmpp = XmppManager.get(this);

        TextView titleView = findViewById(R.id.title);
        TextView avatar = findViewById(R.id.avatar);
        TextView secStatus = findViewById(R.id.secStatus);
        titleView.setText(XmppManager.displayName(title));
        avatar.setText(isShop() ? "🛍" : (title.isEmpty() ? "?" : XmppManager.displayName(title).substring(0, 1).toUpperCase(Locale.getDefault())));
        updateSecStatus(secStatus);

        messages = findViewById(R.id.messages);
        input = findViewById(R.id.input);
        adapter = new MsgAdapter(this);
        messages.setAdapter(adapter);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        android.widget.ImageButton sendBtn = findViewById(R.id.send);
        updateSendIcon(sendBtn);
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) { updateSendIcon(sendBtn); }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        sendBtn.setOnClickListener(v -> {
            if (!input.getText().toString().trim().isEmpty()) send();
            else toast(getString(R.string.voice_demo));
        });
        View attach = findViewById(R.id.attach);
        if (attach != null) attach.setOnClickListener(v -> showAttachMenu());
        findViewById(R.id.video).setOnClickListener(v -> toast(getString(R.string.call_video_soon)));
        findViewById(R.id.phone).setOnClickListener(v -> toast(getString(R.string.call_voice_soon)));
        View emoji = findViewById(R.id.emoji);
        if (emoji != null) emoji.setOnClickListener(v -> showEmojiPicker());

        View shopBtn = findViewById(R.id.shop);
        shopBtn.setVisibility(isShop() ? View.VISIBLE : View.GONE);
        shopBtn.setOnClickListener(v -> openStorefront());

        com.haligali.messenger.util.DeletedChatsStore.forget(this, peer);
        ChatStore.ensureThread(peer, title);
    }

    private boolean isShop() {
        return peer != null && (peer.toLowerCase(Locale.ROOT).startsWith("shop") || peer.contains("shop"));
    }

    private void openStorefront() {
        Intent i = new Intent(this, StorefrontActivity.class);
        i.putExtra(StorefrontActivity.EXTRA_SHOP_JID, peer);
        startActivity(i);
    }

    private void updateSecStatus(TextView tv) {
        if (XmppManager.isEmailPeer(peer)) {
            tv.setText(R.string.chat_email_status);
            return;
        }
        boolean hasKey = xmpp.hasKeyFor(peer);
        tv.setText(hasKey ? getString(R.string.encrypted_lock) : getString(R.string.not_encrypted));
    }

    private void insert(String s) {
        input.getText().insert(input.getSelectionStart(), s);
    }

    private void send() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) return;
        input.setText("");
        final String msgText = text;
        new Thread(() -> {
            xmpp.sendMessage(peer, msgText);
        }).start();
    }

    @Override protected void onResume() {
        super.onResume();
        try { XmppManager.get(this).ensureConnected(); } catch (Throwable ignored) {}
        xmpp.addListener(this);
        closeStoreObserver();
        storeObserver = com.haligali.messenger.data.ChatStoreFlows.observe(this::onStoreChanged);
        refresh();
    }

    @Override protected void onPause() {
        super.onPause();
        xmpp.removeListener(this);
        closeStoreObserver();
    }

    private void refresh() {
        List<Msg> msgs = ChatStore.messagesFor(peer);
        adapter.clear();
        adapter.addAll(msgs);
        adapter.notifyDataSetChanged();
        if (!msgs.isEmpty()) messages.setSelection(msgs.size() - 1);
        View sec = findViewById(R.id.secStatus);
        if (sec instanceof TextView) updateSecStatus((TextView) sec);
    }

    // ---- XmppListener ----
    @Override public void onConnected(String ownBareJid) {}
    @Override public void onDisconnected(String reason) {}
    @Override public void onMessage(Msg msg) { if (peer.equals(msg.peer)) ui.post(this::refresh); }
    @Override public void onKeyUpdate(String p) { if (peer.equals(p)) ui.post(this::refresh); }
    @Override public void onError(String message) { ui.post(() -> toast(message)); }

    public void onStoreChanged() { ui.post(this::refresh); }


    private void updateSendIcon(android.widget.ImageButton btn) {
        if (btn == null || input == null) return;
        boolean hasText = !input.getText().toString().trim().isEmpty();
        btn.setImageResource(hasText ? R.drawable.ic_send : R.drawable.ic_mic);
    }

    private void showAttachMenu() {
        String[] items = new String[]{getString(R.string.attach_photo), getString(R.string.attach_document), getString(R.string.attach_video_file)};
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.attach)
                .setItems(items, (d, which) -> toast(getString(R.string.demo_suffix, items[which])))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showEmojiPicker() {
        String[] emojis = new String[]{"😀","😂","😍","👍","🔥","🎉","😮","😢","🙏","❤️"};
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.emoji)
                .setItems(emojis, (d, which) -> insert(emojis[which]))
                .show();
    }
    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ---- bubble adapter (programmatic, Messenger style) ----
    class MsgAdapter extends ArrayAdapter<Msg> {
        MsgAdapter(Context ctx) { super(ctx, 0); }

        @Override public View getView(int position, View convertView, ViewGroup parent) {
            Msg m = getItem(position);
            Context ctx = getContext();
            float d = ctx.getResources().getDisplayMetrics().density;

            LinearLayout row = new LinearLayout(ctx);
            row.setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(m.outgoing ? Gravity.END : Gravity.START);
            row.setPadding((int)(8*d), (int)(3*d), (int)(8*d), (int)(3*d));

            LinearLayout bubble = new LinearLayout(ctx);
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bp.setMargins((int)(48*d * (m.outgoing ? 1 : 0)), 0, (int)(48*d * (m.outgoing ? 0 : 1)), 0);
            bubble.setLayoutParams(bp);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setBackgroundResource(m.outgoing ? R.drawable.bubble_out : R.drawable.bubble_in);
            bubble.setPadding((int)(12*d), (int)(8*d), (int)(12*d), (int)(8*d));

            TextView body = new TextView(ctx);
            body.setText(m.text);
            body.setTextColor(m.outgoing
                    ? ctx.getColor(R.color.hg_bubble_out_text)
                    : ctx.getColor(R.color.text_primary));
            body.setTextSize(15);
            body.setMaxWidth((int)(260*d));
            bubble.addView(body);

            LinearLayout meta = new LinearLayout(ctx);
            meta.setOrientation(LinearLayout.HORIZONTAL);
            meta.setGravity(Gravity.END);
            meta.setPadding(0, (int)(2*d), 0, 0);

            if (m.encrypted) {
                ImageView lock = new ImageView(ctx);
                lock.setImageResource(R.drawable.ic_lock);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int)(10*d), (int)(10*d));
                lock.setLayoutParams(lp);
                meta.addView(lock);
            }
            TextView time = new TextView(ctx);
            time.setText(timeFmt.format(new Date(m.timestamp)));
            time.setTextSize(11);
            time.setTextColor(m.outgoing ? ctx.getColor(R.color.hg_meta_on_primary) : ctx.getColor(R.color.text_secondary));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.setMargins((int)(4*d), 0, 0, 0);
            time.setLayoutParams(tlp);
            meta.addView(time);
            bubble.addView(meta);

            row.addView(bubble);
            return row;
        }
    }

    private void closeStoreObserver() {
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Throwable ignored) {}
            storeObserver = null;
        }
    }
}
