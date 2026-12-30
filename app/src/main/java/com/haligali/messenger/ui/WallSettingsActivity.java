package com.haligali.messenger.ui;

import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.BridgeState;
import com.haligali.messenger.util.Str;
import com.haligali.messenger.util.WallPrefs;

import java.util.Set;

/** Polished settings for the Wall feed: filters, channels and Telegram bridge feeds. */
public class WallSettingsActivity extends BaseActivity {
    private interface Change { void onChange(boolean on); }

    private LinearLayout feedCard, channelsCard, bridgeSection, bridgeMasterCard, bridgeChannelsCard;
    private TextView channelsEmpty, bridgeEmpty;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ChatStore.init(this);
        setContentView(R.layout.activity_wall_settings);
        findViewById(R.id.back).setOnClickListener(v -> finish());

        feedCard = findViewById(R.id.feedCard);
        channelsCard = findViewById(R.id.channelsCard);
        channelsEmpty = findViewById(R.id.channelsEmpty);
        bridgeSection = findViewById(R.id.bridgeSection);
        bridgeMasterCard = findViewById(R.id.bridgeMasterCard);
        bridgeChannelsCard = findViewById(R.id.bridgeChannelsCard);
        bridgeEmpty = findViewById(R.id.bridgeEmpty);

        addRow(feedCard,
                Str.get(R.string.wall_only_articles),
                Str.get(R.string.wall_only_articles_hint),
                WallPrefs.onlyArticles(this),
                on -> WallPrefs.setOnlyArticles(this, on));

        renderChannels();
        renderBridge(BridgeState.isConnected(this));
        refreshBridgeStatusAsync();
    }

    @Override protected void onResume() {
        super.onResume();
        renderBridge(BridgeState.isConnected(this));
        refreshBridgeStatusAsync();
    }

    private void refreshBridgeStatusAsync() {
        final boolean before = BridgeState.isConnected(this);
        new Thread(() -> {
            boolean now = BridgeState.refresh(this);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (now != before) renderBridge(now);
            });
        }, "wall-bridge-status").start();
    }

    private void renderChannels() {
        channelsCard.removeAllViews();
        int count = 0;
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null) continue;
            if (ChatStore.isBridgePeer(c.peer)) continue;
            if (ChatStore.typeOf(c.peer) != com.haligali.messenger.model.ChatType.CHANNEL) continue;
            String name = c.title;
            if (name == null || name.trim().isEmpty()) name = XmppManager.displayName(c.peer);
            final String peer = c.peer;
            Set<String> hidden = WallPrefs.hiddenChannels(this);
            addRow(channelsCard, name, null, !hidden.contains(peer),
                    on -> WallPrefs.setHidden(this, peer, !on));
            count++;
        }
        channelsEmpty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        channelsCard.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
    }

    private void renderBridge(boolean connected) {
        bridgeSection.setVisibility(connected ? View.VISIBLE : View.GONE);
        if (!connected) return;
        bridgeMasterCard.removeAllViews();
        boolean enabled = WallPrefs.bridgeEnabled(this);
        addRow(bridgeMasterCard,
                Str.get(R.string.wall_bridge_master),
                Str.get(R.string.wall_bridge_master_hint),
                enabled,
                on -> {
                    WallPrefs.setBridgeEnabled(this, on);
                    renderBridgeFeeds(on);
                });
        renderBridgeFeeds(enabled);
    }

    private void renderBridgeFeeds(boolean enabled) {
        bridgeChannelsCard.removeAllViews();
        bridgeChannelsCard.setAlpha(enabled ? 1f : 0.45f);
        int count = 0;
        Set<String> hidden = WallPrefs.hiddenBridgeChannels(this);
        for (Conversation c : ChatStore.conversations()) {
            if (c == null || c.peer == null || !ChatStore.isBridgePeer(c.peer)) continue;
            String name = c.title;
            if (name == null || name.trim().isEmpty()) name = XmppManager.displayName(c.peer);
            final String peer = c.peer;
            SwitchCompat sw = addRow(bridgeChannelsCard, name, null, !hidden.contains(peer),
                    on -> WallPrefs.setBridgeHidden(this, peer, !on));
            sw.setEnabled(enabled);
            count++;
        }
        bridgeEmpty.setVisibility(count == 0 ? View.VISIBLE : View.GONE);
        bridgeChannelsCard.setVisibility(count == 0 ? View.GONE : View.VISIBLE);
    }

    private SwitchCompat addRow(LinearLayout parent, String title, String desc,
                                boolean checked, Change change) {
        LayoutInflater inflater = LayoutInflater.from(this);
        if (parent.getChildCount() > 0) {
            View divider = new View(this);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            dlp.setMargins(dp(14), 0, dp(14), 0);
            divider.setLayoutParams(dlp);
            divider.setBackgroundColor(ContextCompat.getColor(this, R.color.hg_outline));
            parent.addView(divider);
        }
        View row = inflater.inflate(R.layout.item_wall_setting_row, parent, false);
        TextView titleView = row.findViewById(R.id.rowTitle);
        TextView descView = row.findViewById(R.id.rowDesc);
        SwitchCompat sw = row.findViewById(R.id.rowSwitch);
        titleView.setText(title);
        if (desc != null && !desc.trim().isEmpty()) {
            descView.setText(desc);
            descView.setVisibility(View.VISIBLE);
        } else {
            descView.setVisibility(View.GONE);
        }
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((b, on) -> change.onChange(on));
        parent.addView(row);
        return sw;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
