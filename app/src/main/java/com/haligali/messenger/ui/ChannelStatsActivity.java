package com.haligali.messenger.ui;

import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.RoomStats;
import com.haligali.messenger.util.ViewStore;

import java.text.NumberFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Channel/group statistics screen for owners and admins: audience size,
 * posting activity, views, reactions and comments. Numbers are aggregated
 * locally from this client's message history and view store.
 */
public class ChannelStatsActivity extends BaseActivity {
    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_MEMBER_COUNT = "member_count";

    private String roomJid;
    private String title;
    private boolean isGroup;

    @Override protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_channel_stats);
        ChatStore.init(this);

        roomJid = getIntent() != null ? getIntent().getStringExtra(EXTRA_JID) : null;
        if (roomJid == null) roomJid = "";
        title = getIntent() != null ? getIntent().getStringExtra(EXTRA_TITLE) : null;
        if (title == null || title.isEmpty()) title = XmppManager.displayName(roomJid);
        title = XmppManager.cleanRoomDisplayName(title);
        isGroup = ChatStore.typeOf(roomJid) == ChatType.GROUP;
        final int extraCount = getIntent() != null
                ? getIntent().getIntExtra(EXTRA_MEMBER_COUNT, -1) : -1;

        findViewById(R.id.back).setOnClickListener(v -> finish());
        TextView name = findViewById(R.id.statsRoomName);
        name.setText(title);
        TextView subtitle = findViewById(R.id.statsSubtitle);
        subtitle.setText(isGroup ? R.string.room_stats_subtitle_group : R.string.room_stats_subtitle_channel);
        TextView audienceLabel = findViewById(R.id.statsAudienceLabel);
        audienceLabel.setText(isGroup ? R.string.room_stats_members : R.string.room_stats_subscribers);

        loadStats(extraCount);
    }

    private void loadStats(int extraCount) {
        ProgressBar loading = findViewById(R.id.statsLoading);
        ScrollView content = findViewById(R.id.statsContent);
        loading.setVisibility(View.VISIBLE);
        content.setVisibility(View.GONE);

        new Thread(() -> {
            int count = extraCount;
            if (count <= 0) {
                try {
                    XmppManager xmpp = XmppManager.get(this);
                    List<String> members = xmpp.channelMembers(roomJid);
                    if (members != null && !members.isEmpty()) count = members.size();
                    if (count <= 0 && isGroup) {
                        List<String> occ = xmpp.roomOccupantBareJids(roomJid);
                        if (occ != null) count = occ.size();
                    }
                } catch (Exception ignored) {}
            }
            List<Msg> live = new ArrayList<>();
            List<Integer> views = new ArrayList<>();
            List<Integer> comments = new ArrayList<>();
            try {
                List<Msg> all = ChatStore.messagesFor(roomJid);
                if (all != null) {
                    for (Msg m : all) {
                        if (m == null || m.deletedForAll) continue;
                        live.add(m);
                        views.add(ViewStore.count(this, m.id));
                        comments.add(ChatStore.commentCount(roomJid, m.id));
                    }
                }
            } catch (Exception ignored) {}
            final RoomStats stats = RoomStats.compute(live, views, comments, System.currentTimeMillis());
            final int audience = Math.max(0, count);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                bindStats(stats, audience);
                loading.setVisibility(View.GONE);
                content.setVisibility(View.VISIBLE);
            });
        }, "channel-stats").start();
    }

    private void bindStats(RoomStats s, int audience) {
        NumberFormat nf = NumberFormat.getIntegerInstance(Locale.getDefault());
        setText(R.id.statsAudienceValue, nf.format(audience));
        setText(R.id.statsPosts, nf.format(s.posts));
        setText(R.id.statsViews, nf.format(s.views));
        setText(R.id.statsAvgViews, nf.format(s.avgViews));
        setText(R.id.statsReactions, nf.format(s.reactions));
        setText(R.id.statsComments, nf.format(s.comments));
        setText(R.id.statsMedia, nf.format(s.media));

        TextView empty = findViewById(R.id.statsActivityEmpty);
        LinearLayout bars = findViewById(R.id.statsWeekBars);
        LinearLayout labels = findViewById(R.id.statsWeekLabels);
        bars.removeAllViews();
        labels.removeAllViews();

        int max = 0;
        for (int v : s.weekPosts) max = Math.max(max, v);
        boolean hasWeek = max > 0;
        empty.setVisibility(hasWeek ? View.GONE : View.VISIBLE);
        bars.setVisibility(hasWeek ? View.VISIBLE : View.GONE);
        labels.setVisibility(hasWeek ? View.VISIBLE : View.GONE);
        if (!hasWeek) return;

        float density = getResources().getDisplayMetrics().density;
        int maxBarPx = (int) (112 * density);
        long now = System.currentTimeMillis();
        SimpleDateFormat dayFmt = new SimpleDateFormat("EE", Locale.getDefault());
        for (int i = 0; i < 7; i++) {
            int value = s.weekPosts[i];
            View bar = new View(this);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    0, Math.max((int) (4 * density), maxBarPx * value / Math.max(1, max)), 1f);
            blp.setMarginStart((int) (4 * density));
            blp.setMarginEnd((int) (4 * density));
            bar.setLayoutParams(blp);
            bar.setBackgroundResource(R.drawable.bg_stat_bar);
            if (value == 0) {
                bar.setBackgroundTintList(ColorStateList.valueOf(getColor(R.color.hg_outline)));
            }
            bar.setContentDescription(getString(R.string.room_stats_bar_description,
                    dayLabel(dayFmt, now - (6L - i) * 24L * 60L * 60L * 1000L), value));
            bars.addView(bar);

            TextView label = new TextView(this);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            label.setLayoutParams(llp);
            label.setGravity(Gravity.CENTER);
            label.setText(dayLabel(dayFmt, now - (6L - i) * 24L * 60L * 60L * 1000L));
            label.setTextColor(getColor(R.color.text_secondary));
            label.setTextSize(11);
            labels.addView(label);
        }
    }

    private static String dayLabel(SimpleDateFormat fmt, long ts) {
        String s = fmt.format(new Date(ts));
        if (s == null || s.isEmpty()) return "";
        return s.substring(0, 1).toUpperCase(Locale.getDefault());
    }

    private void setText(int id, String value) {
        TextView tv = findViewById(id);
        if (tv != null) tv.setText(value);
    }
}
