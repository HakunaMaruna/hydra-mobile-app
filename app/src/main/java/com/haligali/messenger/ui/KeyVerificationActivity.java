package com.haligali.messenger.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.OmemoTrustStore;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Peer key verification screen: shows this device's OMEMO fingerprint and the
 * peer's device fingerprints. The user compares them and confirms. A changed
 * fingerprint on an existing device is highlighted with the old and new value.
 */
public class KeyVerificationActivity extends BaseActivity {
    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_TITLE = "title";

    private String peer = "";
    private TextView keysLoading;
    private LinearLayout peerKeysList;
    private TextView refreshButton;
    private boolean loading;
    /** Poll interval while our own OMEMO key is still being published/initialized. */
    private static final long OWN_KEY_RETRY_MS = 1500;
    private final android.os.Handler ownKeyRetryHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable ownKeyRetryRunnable;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_key_verification);
        ChatStoreInit.init(this);

        peer = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_JID);
        if (peer != null) peer = XmppManager.get(this).normalizeJid(peer);
        if (peer == null || peer.isEmpty()) {
            finish();
            return;
        }
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (TextUtils.isEmpty(title)) title = XmppManager.displayName(peer);
        TextView peerName = findViewById(R.id.keyVerificationPeer);
        if (peerName != null) {
            peerName.setText(getString(R.string.key_verification_peer_name, title));
        }
        findViewById(R.id.back).setOnClickListener(v -> finish());

        keysLoading = findViewById(R.id.keysLoading);
        peerKeysList = findViewById(R.id.peerKeysList);
        refreshButton = findViewById(R.id.keyVerificationRefresh);
        if (refreshButton != null) refreshButton.setOnClickListener(v -> loadKeys(true));

        loadKeys(true);
    }

    @Override protected void onDestroy() {
        cancelOwnKeyRetry();
        super.onDestroy();
    }

    /** Stop polling once the screen is gone or the key has been rendered. */
    private void cancelOwnKeyRetry() {
        if (ownKeyRetryRunnable != null) {
            ownKeyRetryHandler.removeCallbacks(ownKeyRetryRunnable);
            ownKeyRetryRunnable = null;
        }
    }

    /**
     * While OMEMO initialization/PEP publish finishes (or the socket is being
     * reconnected) the fingerprint is temporarily null. Poll in the background
     * instead of leaving "key is not ready" on screen until the user guesses
     * to press refresh.
     */
    private void scheduleOwnKeyRetry() {
        if (isFinishing() || isDestroyed() || ownKeyRetryRunnable != null) return;
        final Context app = getApplicationContext();
        ownKeyRetryRunnable = new Runnable() {
            @Override public void run() {
                ownKeyRetryRunnable = null;
                if (isFinishing() || isDestroyed()) return;
                new Thread(() -> {
                    String fp = null;
                    try {
                        fp = XmppManager.get(app).omemoFingerprint();
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("KEYVERIFY", "own key retry failed: " + t);
                    }
                    final String found = fp;
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (found != null && !found.isEmpty()) {
                            renderOwn(found);
                            // Refresh peer devices too now that the manager is usable.
                            loadKeys(true);
                        } else {
                            scheduleOwnKeyRetry();
                        }
                    });
                }, "own-key-retry").start();
            }
        };
        ownKeyRetryHandler.postDelayed(ownKeyRetryRunnable, OWN_KEY_RETRY_MS);
    }

    /** Tiny local init wrapper so this screen can be opened even before a chat list loaded. */
    private static final class ChatStoreInit {
        static void init(Context ctx) {
            try { com.haligali.messenger.data.ChatStore.init(ctx); } catch (Throwable ignored) {}
        }
    }

    private void loadKeys(boolean live) {
        if (loading) return;
        loading = true;
        showLoading(true);
        final String target = peer;
        final Context app = getApplicationContext();
        new Thread(() -> {
            String own = null;
            List<OmemoTrustStore.PeerDevice> keys = new ArrayList<>();
            try { own = XmppManager.get(app).omemoFingerprint(); } catch (Throwable ignored) {}
            try {
                if (live) keys = XmppManager.get(app).omemoPeerKeys(target);
                else keys = OmemoTrustStore.describe(app, target, new HashMap<>());
            } catch (Throwable ignored) {
                try { keys = OmemoTrustStore.describe(app, target, new HashMap<>()); } catch (Throwable ignored2) {}
            }
            final String ownFp = own;
            final List<OmemoTrustStore.PeerDevice> result = keys == null ? new ArrayList<>() : keys;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                loading = false;
                renderOwn(ownFp);
                renderKeys(result);
                showLoading(false);
            });
        }, "key-verification-load").start();
    }

    private void showLoading(boolean on) {
        if (keysLoading != null) {
            keysLoading.setVisibility(on && peerKeysList != null && peerKeysList.getChildCount() == 0
                    ? View.VISIBLE : View.GONE);
        }
        if (refreshButton != null) {
            refreshButton.setEnabled(!on);
            refreshButton.setAlpha(on ? 0.5f : 1f);
        }
    }

    private void renderOwn(String fp) {
        TextView view = findViewById(R.id.ownFingerprint);
        if (view == null) return;
        if (fp == null || fp.isEmpty()) {
            view.setText(R.string.key_verification_unavailable);
            scheduleOwnKeyRetry();
            return;
        }
        cancelOwnKeyRetry();
        view.setText(formatFingerprint(fp));
        final String raw = fp;
        View copy = findViewById(R.id.copyOwnFingerprint);
        if (copy != null) copy.setOnClickListener(v -> {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("fingerprint", raw));
                Toast.makeText(this, R.string.key_verification_copied, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {}
        });
    }

    private void renderKeys(List<OmemoTrustStore.PeerDevice> keys) {
        if (peerKeysList == null) return;
        peerKeysList.removeAllViews();
        if (keys == null || keys.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.key_verification_empty);
            empty.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
            empty.setTextSize(14);
            empty.setPadding(0, dp(8), 0, dp(8));
            peerKeysList.addView(empty);
            return;
        }
        for (OmemoTrustStore.PeerDevice key : keys) peerKeysList.addView(buildDeviceCard(key));
    }

    private View buildDeviceCard(final OmemoTrustStore.PeerDevice key) {
        int colPrimary = ContextCompat.getColor(this, R.color.text_primary);
        int colSecondary = ContextCompat.getColor(this, R.color.text_secondary);
        int colAccent = ContextCompat.getColor(this, R.color.hg_accent);
        int colDanger = ContextCompat.getColor(this, R.color.hg_danger);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.bg_card);
        int pad = dp(16);
        card.setPadding(pad, pad, pad, pad);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        card.setLayoutParams(lp);

        TextView title = new TextView(this);
        title.setText(getString(R.string.key_verification_device, key.deviceId));
        title.setTextColor(colPrimary);
        title.setTextSize(15);
        com.haligali.messenger.util.FontPrefs.applyStyle(title, android.graphics.Typeface.BOLD);
        card.addView(title);

        TextView state = new TextView(this);
        state.setTextSize(13);
        state.setPadding(0, dp(4), 0, 0);
        if (OmemoTrustStore.STATE_CHANGED.equals(key.state)) {
            state.setText(R.string.key_verification_changed);
            state.setTextColor(colDanger);
            com.haligali.messenger.util.FontPrefs.applyStyle(state, android.graphics.Typeface.BOLD);
        } else if (OmemoTrustStore.STATE_VERIFIED.equals(key.state)) {
            state.setText(R.string.key_verification_verified);
            state.setTextColor(colAccent);
        } else {
            state.setText(R.string.key_verification_unverified);
            state.setTextColor(colSecondary);
        }
        card.addView(state);

        if (OmemoTrustStore.STATE_CHANGED.equals(key.state) && !TextUtils.isEmpty(key.previousFingerprint)) {
            TextView oldLabel = new TextView(this);
            oldLabel.setText(R.string.key_verification_old_key);
            oldLabel.setTextColor(colSecondary);
            oldLabel.setTextSize(12);
            oldLabel.setPadding(0, dp(10), 0, dp(2));
            card.addView(oldLabel);

            TextView oldFp = new TextView(this);
            oldFp.setText(formatFingerprint(key.previousFingerprint));
            oldFp.setTextColor(colSecondary);
            oldFp.setTextSize(13);
            oldFp.setTypeface(Typeface.MONOSPACE);
            oldFp.setLineSpacing(dp(4), 1f);
            oldFp.setPaintFlags(oldFp.getPaintFlags() | android.graphics.Paint.STRIKE_THRU_TEXT_FLAG);
            oldFp.setTextIsSelectable(true);
            card.addView(oldFp);

            TextView newLabel = new TextView(this);
            newLabel.setText(R.string.key_verification_new_key);
            newLabel.setTextColor(colSecondary);
            newLabel.setTextSize(12);
            newLabel.setPadding(0, dp(10), 0, dp(2));
            card.addView(newLabel);
        }

        TextView fp = new TextView(this);
        fp.setText(formatFingerprint(key.fingerprint));
        fp.setTextColor(colPrimary);
        fp.setTextSize(13);
        fp.setTypeface(Typeface.MONOSPACE);
        fp.setLineSpacing(dp(4), 1f);
        fp.setTextIsSelectable(true);
        fp.setPadding(0, OmemoTrustStore.STATE_CHANGED.equals(key.state) ? 0 : dp(10), 0, 0);
        card.addView(fp);

        if (!OmemoTrustStore.STATE_VERIFIED.equals(key.state)) {
            TextView confirm = new TextView(this);
            confirm.setText(R.string.key_verification_match);
            confirm.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
            confirm.setTextSize(14);
            com.haligali.messenger.util.FontPrefs.applyStyle(confirm, android.graphics.Typeface.BOLD);
            confirm.setGravity(Gravity.CENTER);
            confirm.setBackgroundResource(R.drawable.bg_btn_secondary);
            confirm.setClickable(true);
            confirm.setFocusable(true);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
            blp.topMargin = dp(12);
            confirm.setLayoutParams(blp);
            confirm.setOnClickListener(v -> confirmKey(key));
            card.addView(confirm);
        }
        return card;
    }

    private void confirmKey(final OmemoTrustStore.PeerDevice key) {
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.key_verification_confirm_title)
                .setMessage(R.string.key_verification_confirm_text)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.key_verification_confirm_ok, (d, w) -> {
                    boolean ok = OmemoTrustStore.confirm(this, peer, key.deviceId, key.fingerprint);
                    Toast.makeText(this, ok ? R.string.key_verification_confirmed
                            : R.string.key_verification_confirm_failed, Toast.LENGTH_SHORT).show();
                    loadKeys(false);
                })
                .show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private static String formatFingerprint(String fp) {
        if (fp == null) return "";
        String clean = fp.replaceAll("\\s+", "").replace(":", "").toUpperCase(java.util.Locale.ROOT);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < clean.length(); i++) {
            if (i > 0 && i % 8 == 0) sb.append(' ');
            if (i > 0 && i % 32 == 0) sb.append('\n');
            sb.append(clean.charAt(i));
        }
        return sb.toString().trim();
    }
}
