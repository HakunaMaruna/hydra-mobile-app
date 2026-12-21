package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.MediaStore;

import java.util.ArrayList;
import java.util.List;

/**
 * Replies to one message in a separate thread: the list shows only messages
 * whose reply target is the root, and the composer sends with that target.
 */
public class ThreadActivity extends AppCompatActivity {

    private static final String EXTRA_PEER = "peer";
    private static final String EXTRA_ROOT_ID = "rootId";
    private static final String EXTRA_ROOT_TEXT = "rootText";
    private static final String EXTRA_TITLE = "title";

    private String peer;
    private String rootId;
    private String rootText;
    private String title;

    private RecyclerView list;
    private TextView empty;
    private EditText input;
    private ImageButton send;
    private MessageAdapter adapter;
    private XmppManager xmpp;
    /** Reactive store subscription (2.2.3); closed in onPause/onStop. */
    private AutoCloseable storeObserver;

    @NonNull public static Intent intent(@NonNull Context ctx, @NonNull String peer, @NonNull String rootId, @Nullable String rootText, @Nullable String title) {
        Intent i = new Intent(ctx, ThreadActivity.class);
        i.putExtra(EXTRA_PEER, peer);
        i.putExtra(EXTRA_ROOT_ID, rootId);
        i.putExtra(EXTRA_ROOT_TEXT, rootText == null ? "" : rootText);
        i.putExtra(EXTRA_TITLE, title == null ? "" : title);
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_thread);

        peer = getIntent().getStringExtra(EXTRA_PEER);
        rootId = getIntent().getStringExtra(EXTRA_ROOT_ID);
        rootText = getIntent().getStringExtra(EXTRA_ROOT_TEXT);
        title = getIntent().getStringExtra(EXTRA_TITLE);
        if (peer == null || rootId == null) { finish(); return; }

        xmpp = XmppManager.get(this);

        findViewById(R.id.threadBack).setOnClickListener(v -> finish());
        TextView subtitle = findViewById(R.id.threadSubtitle);
        if (subtitle != null) {
            String shown = rootText == null || rootText.trim().isEmpty()
                    ? getString(R.string.thread_title) : rootText.trim();
            subtitle.setText(shown);
        }

        list = findViewById(R.id.threadList);
        empty = findViewById(R.id.threadEmpty);
        input = findViewById(R.id.threadInput);
        send = findViewById(R.id.threadSend);

        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new MessageAdapter();
        adapter.setCommentsMode(true);
        adapter.setThreadPostId(rootId);
        if (XmppManager.isConferenceJid(peer)) adapter.setGroupMode(true);
        adapter.setActionListener(new MessageAdapter.ActionListener() {
            @Override public void onRetry(Msg msg) {}
            @Override public void onMessageAction(Msg msg, View anchor) { showReplyActions(msg, anchor); }
            @Override public void onReplyJump(String replyToId) { jumpTo(replyToId); }
            @Override public void onLike(Msg msg, View anchor) {}
            @Override public void onThreadOpen(Msg msg) {}
        });
        list.setAdapter(adapter);

        send.setOnClickListener(v -> sendReply());
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        closeStoreObserver();
        storeObserver = com.haligali.messenger.data.ChatStoreFlows.observe(this::onStoreChanged);
        refresh();
    }

    @Override
    protected void onPause() {
        closeStoreObserver();
        super.onPause();
    }

    public void onStoreChanged() {
        runOnUiThread(this::refresh);
    }

    private void refresh() {
        List<Msg> all = ChatStore.messagesFor(peer);
        List<Msg> replies = new ArrayList<>();
        for (Msg m : all) {
            if (m != null && !m.deletedForAll && rootId.equals(m.replyToId)) replies.add(m);
        }
        adapter.setItems(replies);
        if (empty != null) empty.setVisibility(replies.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void sendReply() {
        String text = input == null ? "" : input.getText().toString().trim();
        if (text.isEmpty()) return;
        final String body = text;
        input.setText("");
        new Thread(() -> {
            boolean ok;
            try {
                String preview = rootText == null ? "" : rootText;
                String sender = title == null ? "" : title;
                if (XmppManager.isConferenceJid(peer)) {
                    String[] err = new String[1];
                    ok = xmpp.sendChannelMessage(peer, body, false, err, rootId, sender + ": " + preview);
                } else {
                    ok = xmpp.sendMessage(peer, body, rootId, sender + ": " + preview, false);
                }
            } catch (Throwable t) {
                ok = false;
            }
            if (!ok) {
                runOnUiThread(() -> Toast.makeText(this,
                        R.string.thread_send_failed, Toast.LENGTH_SHORT).show());
            }
        }, "send-thread-reply").start();
    }

    /** Long-press on a reply opens the standard themed action list. */
    private void showReplyActions(Msg msg, View anchor) {
        java.util.List<String> actions = new java.util.ArrayList<>();
        actions.add(getString(R.string.thread_action_reply));
        actions.add(getString(R.string.thread_action_copy));
        actions.add(getString(R.string.thread_open_chat));
        com.haligali.messenger.ui.modal.ModalUi.showListPicker(this, list,
                getString(R.string.thread_title), actions, which -> {
                    if (which == 0) {
                        if (input != null) {
                            input.requestFocus();
                            input.post(() -> {
                                android.view.inputmethod.InputMethodManager im =
                                        (android.view.inputmethod.InputMethodManager)
                                                getSystemService(INPUT_METHOD_SERVICE);
                                if (im != null) im.showSoftInput(input, 0);
                            });
                        }
                    } else if (which == 1) {
                        String text = msg.text == null ? ""
                                : com.haligali.messenger.ui.RichText.toPlain(msg.text);
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("text", text));
                            Toast.makeText(this, R.string.thread_copied, Toast.LENGTH_SHORT).show();
                        }
                    } else {
                        finish();
                    }
                });
    }

    private void jumpTo(String id) {
        if (id == null || adapter == null) return;
        int pos = adapter.indexOfId(id);
        if (pos >= 0 && list != null) list.scrollToPosition(pos);
    }

    private void closeStoreObserver() {
        if (storeObserver != null) {
            try { storeObserver.close(); } catch (Throwable ignored) {}
            storeObserver = null;
        }
    }
}
