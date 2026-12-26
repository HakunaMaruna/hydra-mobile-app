package com.haligali.messenger.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.ChannelInviteStore;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.FriendsStore;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Full screen "invite friends" of a channel.
 *
 * <p>Nobody is added to a channel from here: the screen only sends invitations.
 * A person becomes a subscriber on their own device, after they accept. The
 * search covers the friend list and, for two or more letters, the server's user
 * directory. People already in the channel are hidden, people with a waiting
 * invitation stay in the list with the "Приглашён" mark.
 */
public class ChannelInviteActivity extends BaseActivity {

    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_TITLE = "title";

    private String roomJid = "";
    private XmppManager xmpp;

    private EditText search;
    private LinearLayout list;
    private TextView empty;
    private TextView inviteButton;
    private TextView pickedCount;

    private final List<String> friends = new ArrayList<>();
    private final List<String> members = new ArrayList<>();
    private final List<String> serverResults = new ArrayList<>();
    private final Set<String> picked = new LinkedHashSet<>();
    private final Set<String> invited = new LinkedHashSet<>();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable pendingSearch;
    private boolean sending;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_channel_invite);

        roomJid = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_JID);
        if (roomJid == null) roomJid = "";
        xmpp = XmppManager.get(this);

        search = findViewById(R.id.inviteSearch);
        list = findViewById(R.id.inviteList);
        empty = findViewById(R.id.inviteEmpty);
        inviteButton = findViewById(R.id.btnInvite);
        pickedCount = findViewById(R.id.invitePickedCount);

        findViewById(R.id.inviteBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnCancel).setOnClickListener(v -> finish());
        inviteButton.setOnClickListener(v -> sendInvites());

        for (String jid : FriendsStore.list(this)) addUnique(friends, jid);
        invited.addAll(ChannelInviteStore.sent(this, roomJid));

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { onQueryChanged(s.toString()); }
        });

        render();
        loadMembers();
    }

    @Override protected void onResume() {
        super.onResume();
        // Refresh membership state each time the screen becomes visible:
        // a declined or departed member can be invited again.
        loadMembers();
    }

    /** The channel already has these people: they are not offered again. */
    private void loadMembers() {
        new Thread(() -> {
            List<String> found = new ArrayList<>();
            try { found = xmpp.channelMembers(roomJid); } catch (Throwable t) {
                DiagLog.w("CHANNEL", "members failed: " + t);
            }
            final List<String> result = found;
            runOnUiThread(() -> {
                members.clear();
                for (String jid : result) addUnique(members, jid);
                // A sent mark ends when the person joins the channel.
                // It also ends when the person declined, left, or was removed:
                // anyone not a current member can be invited again.
                for (String jid : new ArrayList<>(invited)) {
                    boolean stillMember = containsIgnoreCase(members, jid);
                    if (!stillMember) {
                        invited.remove(jid);
                        ChannelInviteStore.removeSent(this, roomJid, jid);
                    }
                }
                render();
            });
        }, "invite-members").start();
    }

    private void onQueryChanged(String text) {
        render();
        if (pendingSearch != null) handler.removeCallbacks(pendingSearch);
        final String query = text == null ? "" : text.trim();
        if (query.length() < 2) return;
        pendingSearch = () -> searchServer(query);
        handler.postDelayed(pendingSearch, 450);
    }

    /** Server directory search; the answer may be empty on a small server. */
    private void searchServer(final String query) {
        new Thread(() -> {
            List<String> found = new ArrayList<>();
            try { found = xmpp.searchUsers(query); } catch (Throwable ignored) {}
            final List<String> result = found;
            runOnUiThread(() -> {
                serverResults.clear();
                for (String jid : result) addUnique(serverResults, jid);
                if (query.equalsIgnoreCase(String.valueOf(search.getText()).trim())) render();
            });
        }, "invite-search").start();
    }

    private void render() {
        if (list == null) return;
        list.removeAllViews();
        String q = search.getText().toString().trim().toLowerCase(Locale.getDefault());

        List<String> all = new ArrayList<>();
        for (String jid : friends) addUnique(all, jid);
        for (String jid : serverResults) addUnique(all, jid);

        int shown = 0;
        for (String jid : all) {
            if (jid == null || jid.trim().isEmpty()) continue;
            final boolean isMember = containsIgnoreCase(members, jid);
            String name = XmppManager.displayName(jid);
            if (name == null || name.trim().isEmpty()) name = jid;
            if (!q.isEmpty()
                    && !name.toLowerCase(Locale.getDefault()).contains(q)
                    && !jid.toLowerCase(Locale.getDefault()).contains(q)) continue;

            View row = getLayoutInflater().inflate(R.layout.item_channel_invite_user, list, false);
            TextView avatar = row.findViewById(R.id.userAvatar);
            avatar.setText(name.substring(0, 1).toUpperCase(Locale.getDefault()));
            ((TextView) row.findViewById(R.id.userName)).setText(name);
            TextView jidView = row.findViewById(R.id.userJid);
            if (jidView != null) jidView.setVisibility(View.GONE);

            final String friend = jid;
            final boolean done = invited.contains(friend);
            final boolean blocked = done || isMember;
            ImageView check = row.findViewById(R.id.userCheck);
            TextView label = row.findViewById(R.id.userInvited);
            check.setVisibility(blocked ? View.GONE : View.VISIBLE);
            check.setImageResource(picked.contains(friend)
                    ? R.drawable.ic_check_circle_on : R.drawable.ic_check_circle_off);
            label.setVisibility(blocked ? View.VISIBLE : View.GONE);
            if (isMember) label.setText(R.string.channel_member_already);
            else if (done) label.setText(R.string.channel_invite_already);

            row.setOnClickListener(v -> {
                if (sending) return;
                if (isMember) {
                    Toast.makeText(this, R.string.channel_member_already,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (invited.contains(friend)) {
                    Toast.makeText(this, R.string.channel_invite_already,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (picked.contains(friend)) picked.remove(friend);
                else picked.add(friend);
                render();
            });
            list.addView(row);
            shown++;
        }
        empty.setVisibility(shown == 0 ? View.VISIBLE : View.GONE);
        updateFooter();
    }

    private void updateFooter() {
        int count = picked.size();
        boolean ready = count > 0 && !sending;
        inviteButton.setEnabled(ready);
        inviteButton.setAlpha(ready ? 1f : 0.5f);
        // The button itself stays a plain "Invite"; how many people are
        // picked is shown in its own line above the list.
        if (sending) inviteButton.setText(R.string.channel_invite_sending);
        else inviteButton.setText(R.string.channel_invite_action);
        if (pickedCount != null) {
            if (count > 0) {
                pickedCount.setText(getString(R.string.channel_invite_picked_count, count));
                pickedCount.setVisibility(View.VISIBLE);
            } else {
                pickedCount.setVisibility(View.GONE);
            }
        }
    }

    private void sendInvites() {
        if (sending || picked.isEmpty()) return;
        sending = true;
        updateFooter();
        final List<String> batch = new ArrayList<>(picked);
        new Thread(() -> {
            final List<String> sent = new ArrayList<>();
            String[] firstError = new String[1];
            for (String jid : batch) {
                try {
                    if (xmpp.inviteToChannel(roomJid, jid, firstError)) {
                        sent.add(jid);
                        ChannelInviteStore.addSent(this, roomJid, jid);
                    }
                } catch (Throwable t) {
                    DiagLog.w("CHANNEL", "invite failed " + jid + ": " + t);
                    if (firstError[0] == null) firstError[0] = String.valueOf(t);
                }
            }
            runOnUiThread(() -> {
                sending = false;
                invited.addAll(sent);
                picked.removeAll(sent);
                if (sent.isEmpty() && firstError[0] != null) {
                    Toast.makeText(this, getString(R.string.channel_invite_failed)
                            + ": " + firstError[0], Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, getResources().getQuantityString(
                            R.plurals.channel_invites_sent, sent.size(), sent.size()),
                            Toast.LENGTH_SHORT).show();
                }
                if (!sent.isEmpty()) {
                    // Back to the subscribers screen: the invites are on their way.
                    finish();
                    return;
                }
                render();
            });
        }, "channel-invite").start();
    }

    private static void addUnique(List<String> target, String jid) {
        if (jid == null) return;
        String value = jid.trim();
        if (value.isEmpty()) return;
        if (containsIgnoreCase(target, value)) return;
        target.add(value);
    }

    private static boolean containsIgnoreCase(List<String> values, String value) {
        if (value == null) return false;
        for (String s : values) if (s.equalsIgnoreCase(value)) return true;
        return false;
    }
}
