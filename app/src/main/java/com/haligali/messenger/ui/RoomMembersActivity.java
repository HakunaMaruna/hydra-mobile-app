package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.ChannelInviteStore;
import com.haligali.messenger.util.RoleStore;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Searchable members page for a room, sectioned like Telegram:
 * administrators, participants, banned. Managers tap to ban/unban and
 * long-press to mute/unmute; everyone else opens the member profile.
 */
public class RoomMembersActivity extends AppCompatActivity {
    public static final String EXTRA_ROOM = "room";

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_MEMBER = 1;

    private String roomJid;
    private boolean isMgr;
    private final List<String> admins = new ArrayList<>();
    private final Set<String> owners = new HashSet<>();
    private final List<String> participants = new ArrayList<>();
    private final List<String> bannedList = new ArrayList<>();
    private final Set<String> banned = new HashSet<>();
    private final Set<String> pending = new HashSet<>();
    private final List<Object> rows = new ArrayList<>();
    private MembersAdapter adapter;
    private TextView emptyView;
    private String query = "";

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_room_members);
        roomJid = getIntent() != null ? getIntent().getStringExtra(EXTRA_ROOM) : null;
        findViewById(R.id.back).setOnClickListener(v -> finish());
        emptyView = findViewById(R.id.membersEmpty);

        RecyclerView rv = findViewById(R.id.membersRv);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new MembersAdapter();
        rv.setAdapter(adapter);

        android.widget.EditText search = findViewById(R.id.memberSearch);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s == null ? "" : s.toString();
                applyFilter();
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        findViewById(R.id.inviteFriends).setOnClickListener(v -> {
            Intent i = new Intent(this, ChannelSettingsActivity.class);
            i.putExtra(ChannelSettingsActivity.EXTRA_JID, roomJid);
            i.putExtra(ChannelSettingsActivity.EXTRA_INVITE, true);
            startActivity(i);
        });

        try { RoleStore.refreshAsync(this); } catch (Throwable ignored) {}
        load();
    }

    private void load() {
        new Thread(() -> {
            List<String> adminList = new ArrayList<>();
            Set<String> ownerSet = new HashSet<>();
            Set<String> partSet = new LinkedHashSet<>();
            Set<String> banSet = new LinkedHashSet<>();
            Set<String> pend = new HashSet<>();
            boolean mgr = false;
            try {
                XmppManager xmpp = XmppManager.get(this);
                try {
                    for (String j : xmpp.channelOwners(roomJid)) ownerSet.add(j.toLowerCase(Locale.ROOT));
                } catch (Throwable ignored) {}
                try { adminList.addAll(xmpp.channelAdmins(roomJid)); } catch (Throwable ignored) {}
                try {
                    for (String j : xmpp.roomOutcasts(roomJid)) banSet.add(j);
                } catch (Throwable ignored) {}
                try {
                    List<String> m = xmpp.channelMembers(roomJid);
                    if (m != null) partSet.addAll(m);
                } catch (Throwable ignored) {}
                try {
                    List<String> occ = xmpp.roomOccupantBareJids(roomJid);
                    if (occ != null) partSet.addAll(occ);
                } catch (Throwable ignored) {}
                List<String> p = ChannelInviteStore.sent(this, roomJid);
                if (p != null) for (String j : p) pend.add(j.toLowerCase(Locale.ROOT));
                mgr = xmpp.isRoomManager(roomJid, xmpp.ownBareJid());
            } catch (Throwable ignored) {}
            // Banned and admins are not participants even if an old affiliation lingers.
            Set<String> adminLower = new HashSet<>();
            for (String j : adminList) adminLower.add(j.toLowerCase(Locale.ROOT));
            partSet.removeIf(j -> adminLower.contains(j.toLowerCase(Locale.ROOT))
                    || banSet.contains(j));
            final List<String> fAdmins = adminList;
            final Set<String> fOwners = ownerSet;
            final List<String> fParts = new ArrayList<>(partSet);
            final List<String> fBanned = new ArrayList<>(banSet);
            final Set<String> fPend = pend;
            final boolean fmgr = mgr;
            runOnUiThread(() -> {
                isMgr = fmgr;
                admins.clear(); admins.addAll(fAdmins);
                owners.clear(); owners.addAll(fOwners);
                participants.clear(); participants.addAll(fParts);
                bannedList.clear(); bannedList.addAll(fBanned);
                banned.clear();
                for (String j : fBanned) banned.add(j.toLowerCase(Locale.ROOT));
                pending.clear(); pending.addAll(fPend);
                applyFilter();
            });
        }, "room-members").start();
    }

    private boolean matches(String jid) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return true;
        return jid.toLowerCase(Locale.ROOT).contains(needle)
                || XmppManager.displayName(jid).toLowerCase(Locale.ROOT).contains(needle);
    }

    private void addSection(String title, List<String> jids) {
        List<String> filtered = new ArrayList<>();
        for (String j : jids) if (matches(j)) filtered.add(j);
        if (filtered.isEmpty()) return;
        rows.add(title);
        rows.addAll(filtered);
    }

    private void applyFilter() {
        rows.clear();
        addSection(getString(R.string.room_section_admins), admins);
        addSection(getString(R.string.room_section_participants), participants);
        addSection(getString(R.string.room_section_banned), bannedList);
        if (adapter != null) adapter.notifyDataSetChanged();
        if (emptyView != null) emptyView.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void confirmKick(String jid) {
        String own = XmppManager.get(this).ownBareJid();
        if (own != null && own.equalsIgnoreCase(jid)) return;
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setMessage(R.string.room_member_kick_confirm)
                .setPositiveButton(R.string.room_member_kick, (d, w) -> {
                    new Thread(() -> {
                        try { XmppManager.get(this).removeRoomMember(roomJid, jid); } catch (Throwable ignored) {}
                        runOnUiThread(this::load);
                    }, "member-kick").start();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmUnban(String jid) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setMessage(R.string.room_member_unban_confirm)
                .setPositiveButton(R.string.room_member_unban, (d, w) -> {
                    new Thread(() -> {
                        try { XmppManager.get(this).unbanRoomUser(roomJid, jid); } catch (Throwable ignored) {}
                        runOnUiThread(this::load);
                    }, "member-unban").start();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showMuteMenu(String jid) {
        String[] items = {getString(R.string.room_member_mute), getString(R.string.room_member_unmute)};
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setItems(items, (d, w) -> {
                    final boolean voice = w == 1;
                    new Thread(() -> {
                        boolean ok = false;
                        try { ok = XmppManager.get(this).setRoomVoice(roomJid, jid, voice); } catch (Throwable ignored) {}
                        final boolean done = ok;
                        runOnUiThread(() -> android.widget.Toast.makeText(this,
                                done ? R.string.room_member_moderation_done : R.string.err_no_connection,
                                android.widget.Toast.LENGTH_SHORT).show());
                    }, "member-voice").start();
                })
                .show();
    }

    private void openProfile(String jid) {
        Intent i = new Intent(this, ProfileActivity.class);
        i.putExtra(ProfileActivity.EXTRA_JID, jid);
        i.putExtra(ProfileActivity.EXTRA_TITLE, XmppManager.displayName(jid));
        startActivity(i);
    }

    private class MembersAdapter extends RecyclerView.Adapter<MembersAdapter.Holder> {
        @Override public int getItemViewType(int pos) {
            return rows.get(pos) instanceof String ? TYPE_HEADER : TYPE_MEMBER;
        }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int vt) {
            if (vt == TYPE_HEADER) {
                TextView tv = new TextView(RoomMembersActivity.this);
                tv.setPadding(dp(16), dp(14), dp(16), dp(8));
                // Section strip: a surface bar with a muted label and a
                // member count, so administrators/participants/banned read
                // as separate blocks instead of one continuous text list.
                tv.setBackgroundColor(getColor(R.color.hg_surface_2));
                tv.setTextColor(getColor(R.color.text_secondary));
                tv.setTextSize(13);
                tv.setTypeface(null, android.graphics.Typeface.BOLD);
                tv.setLetterSpacing(0.06f);
                return new Holder(tv, null, null, null);
            }
            LinearLayout row = new LinearLayout(RoomMembersActivity.this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackgroundResource(android.R.drawable.list_selector_background);
            LinearLayout inner = new LinearLayout(RoomMembersActivity.this);
            inner.setOrientation(LinearLayout.HORIZONTAL);
            inner.setGravity(android.view.Gravity.CENTER_VERTICAL);
            inner.setPadding(dp(16), dp(10), dp(16), dp(10));
            TextView avatar = new TextView(RoomMembersActivity.this);
            avatar.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
            avatar.setBackgroundResource(R.drawable.avatar_bg);
            avatar.setGravity(android.view.Gravity.CENTER);
            avatar.setTextColor(getColor(R.color.white));
            avatar.setTextSize(16);
            avatar.setTypeface(null, android.graphics.Typeface.BOLD);
            inner.addView(avatar);
            LinearLayout texts = new LinearLayout(RoomMembersActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textsLp.setMarginStart(dp(12));
            texts.setLayoutParams(textsLp);
            TextView name = new TextView(RoomMembersActivity.this);
            name.setTextColor(getColor(R.color.text_primary));
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(name);
            TextView mark = new TextView(RoomMembersActivity.this);
            mark.setTextColor(getColor(R.color.text_secondary));
            mark.setTextSize(13);
            mark.setSingleLine(true);
            mark.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(mark);
            inner.addView(texts);
            row.addView(inner);
            View divider = new View(RoomMembersActivity.this);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            divLp.setMarginStart(dp(68));
            divider.setLayoutParams(divLp);
            divider.setBackgroundColor(getColor(R.color.hg_surface_3));
            row.addView(divider);
            return new Holder(row, name, mark, avatar);
        }

        @Override public void onBindViewHolder(Holder h, int pos) {
            Object row = rows.get(pos);
            if (row instanceof String) {
                int count = 0;
                for (int i = pos + 1; i < rows.size() && !(rows.get(i) instanceof String); i++) count++;
                ((TextView) h.row).setText(
                        ((String) row).toUpperCase(Locale.getDefault()) + "  ·  " + count);
                h.row.setOnClickListener(null);
                h.row.setOnLongClickListener(null);
                return;
            }
            final String jid = (String) row;
            String lower = jid.toLowerCase(Locale.ROOT);
            String display = XmppManager.displayName(jid);
            h.name.setText(display);
            if (h.avatar != null) {
                String seed = display == null || display.isEmpty() ? jid : display;
                h.avatar.setText(seed.substring(0, 1).toUpperCase(Locale.getDefault()));
            }
            String mark = "";
            if (banned.contains(lower)) {
                mark = "  ·  " + getString(R.string.room_member_banned_label);
            } else if (owners.contains(lower)) {
                mark = "  ·  " + getString(R.string.room_owner_label);
            } else if (adminsContains(lower)) {
                mark = "  ·  " + getString(R.string.room_admin_label);
            }
            if (RoleStore.isModerator(RoomMembersActivity.this, jid)) {
                mark += "  ·  " + getString(R.string.tag_moderator);
            }
            if (mark.isEmpty() && pending.contains(lower)) {
                mark = "  ·  " + getString(R.string.channel_invited);
            }
            h.mark.setText(jid + mark);
            h.mark.setTextColor(getColor(
                    mark.isEmpty() ? R.color.text_secondary : R.color.hg_accent));
            if (isMgr) {
                h.row.setOnClickListener(v -> {
                    if (banned.contains(lower)) confirmUnban(jid);
                    else confirmKick(jid);
                });
                h.row.setOnLongClickListener(v -> {
                    showMuteMenu(jid);
                    return true;
                });
            } else {
                h.row.setOnClickListener(v -> openProfile(jid));
                h.row.setOnLongClickListener(null);
            }
        }

        private boolean adminsContains(String lower) {
            for (String a : admins) if (a.toLowerCase(Locale.ROOT).equals(lower)) return true;
            return false;
        }

        @Override public int getItemCount() { return rows.size(); }

        class Holder extends RecyclerView.ViewHolder {
            final View row; final TextView name; final TextView mark; final TextView avatar;
            Holder(View r, TextView n, TextView m, TextView a) {
                super(r); row = r; name = n; mark = m; avatar = a;
            }
        }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
}
