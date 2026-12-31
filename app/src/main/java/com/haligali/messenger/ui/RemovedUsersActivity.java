package com.haligali.messenger.ui;

import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.ui.modal.AppDialogs;
import com.haligali.messenger.util.FontPrefs;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Telegram-style "Removed users" screen for a group: lists banned (outcast)
 * members and lets a manager unban them.
 */
public class RemovedUsersActivity extends BaseActivity {
    public static final String EXTRA_ROOM = "room";

    private String roomJid;
    private final List<String> users = new ArrayList<>();
    private Adapter adapter;
    private TextView emptyView;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_removed_users);
        roomJid = getIntent() != null ? getIntent().getStringExtra(EXTRA_ROOM) : null;
        if (roomJid == null) roomJid = "";
        findViewById(R.id.back).setOnClickListener(v -> finish());
        emptyView = findViewById(R.id.removedEmpty);

        RecyclerView rv = findViewById(R.id.removedRv);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new Adapter();
        rv.setAdapter(adapter);
        load();
    }

    private void load() {
        new Thread(() -> {
            final List<String> list = new ArrayList<>();
            try {
                List<String> out = XmppManager.get(this).roomOutcasts(roomJid);
                if (out != null) list.addAll(out);
            } catch (Exception ignored) {}
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                users.clear();
                users.addAll(list);
                adapter.notifyDataSetChanged();
                emptyView.setVisibility(users.isEmpty() ? View.VISIBLE : View.GONE);
            });
        }, "removed-users").start();
    }

    private void confirmUnban(String jid) {
        View v = getLayoutInflater().inflate(R.layout.dialog_confirm, null, false);
        ((TextView) v.findViewById(R.id.confirmTitle)).setText(R.string.room_member_unban);
        ((TextView) v.findViewById(R.id.confirmMessage)).setText(R.string.room_member_unban_confirm);
        Button ok = v.findViewById(R.id.confirmOk);
        ok.setText(R.string.room_member_unban);
        final AlertDialog dlg = AppDialogs.builder(this).setView(v).create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        View close = v.findViewById(R.id.confirmClose);
        if (close != null) close.setOnClickListener(x -> dlg.dismiss());
        View cancel = v.findViewById(R.id.confirmCancel);
        if (cancel != null) cancel.setOnClickListener(x -> dlg.dismiss());
        ok.setOnClickListener(x -> {
            dlg.dismiss();
            new Thread(() -> {
                boolean done = false;
                try { done = XmppManager.get(this).unbanRoomUser(roomJid, jid); } catch (Exception ignored) {}
                final boolean okDone = done;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, okDone ? R.string.room_member_moderation_done
                            : R.string.room_member_kick_failed, Toast.LENGTH_SHORT).show();
                    if (okDone) load();
                });
            }, "removed-unban").start();
        });
        dlg.show();
        if (dlg.getWindow() != null) {
            int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
            dlg.getWindow().setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            LinearLayout row = new LinearLayout(RemovedUsersActivity.this);
            row.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(10), dp(16), dp(10));

            TextView avatar = new TextView(RemovedUsersActivity.this);
            avatar.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
            avatar.setBackgroundResource(R.drawable.avatar_bg);
            avatar.setGravity(Gravity.CENTER);
            avatar.setTextColor(getColor(R.color.white));
            avatar.setTextSize(16);
            FontPrefs.applyStyle(avatar, Typeface.BOLD);
            row.addView(avatar);

            LinearLayout texts = new LinearLayout(RemovedUsersActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.setMarginStart(dp(12));
            texts.setLayoutParams(lp);
            TextView name = new TextView(RemovedUsersActivity.this);
            name.setTextColor(getColor(R.color.text_primary));
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(name);
            TextView handle = new TextView(RemovedUsersActivity.this);
            handle.setTextColor(getColor(R.color.text_secondary));
            handle.setTextSize(13);
            handle.setSingleLine(true);
            handle.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(handle);
            row.addView(texts);

            Button unban = new Button(RemovedUsersActivity.this);
            unban.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)));
            unban.setText(R.string.room_member_unban);
            unban.setAllCaps(false);
            unban.setTextSize(13);
            unban.setTextColor(getColor(R.color.text_primary));
            unban.setBackgroundResource(R.drawable.bg_btn_secondary);
            unban.setPadding(dp(12), 0, dp(12), 0);
            unban.setMinWidth(0);
            unban.setMinimumWidth(0);
            row.addView(unban);

            return new Holder(row, name, handle, avatar, unban);
        }

        @Override public void onBindViewHolder(@NonNull Holder h, int position) {
            final String jid = users.get(position);
            String display = XmppManager.displayName(jid);
            h.name.setText(display);
            h.avatar.setText(display == null || display.isEmpty()
                    ? "?" : display.substring(0, 1).toUpperCase(Locale.getDefault()));
            String lower = jid.toLowerCase(Locale.ROOT);
            String local = lower.contains("@") ? lower.substring(0, lower.indexOf('@')) : lower;
            h.handle.setText("@" + local);
            h.unban.setOnClickListener(v -> confirmUnban(jid));
        }

        @Override public int getItemCount() { return users.size(); }

        class Holder extends RecyclerView.ViewHolder {
            final TextView name, handle, avatar;
            final Button unban;
            Holder(View r, TextView n, TextView h, TextView a, Button u) {
                super(r); name = n; handle = h; avatar = a; unban = u;
            }
        }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
}
