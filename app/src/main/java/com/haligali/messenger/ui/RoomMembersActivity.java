package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.ChannelInviteStore;
import com.haligali.messenger.util.Permissions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Searchable members page for a room, sectioned like Telegram:
 * administrators, participants, banned. Room moderators receive actions
 * according to their room role and the target's position in the hierarchy.
 */
public class RoomMembersActivity extends BaseActivity {
    public static final String EXTRA_ROOM = "room";

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_MEMBER = 1;

    /**
     * Section header row. Must be a distinct type from member rows (bare JID
     * strings): when both were plain Strings, every row rendered as a header
     * — members showed as uppercase "headers" with a permanent "· 0" count
     * and wrap-content widths (the staircase blocks).
     */
    private static final class Header {
        final String title;
        Header(String title) { this.title = title; }
    }

    private String roomJid;
    private boolean isChannelRoom;
    private boolean isMgr;
    private String ownRole = "";
    private final java.util.Map<String, String> memberRoles = new java.util.HashMap<>();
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
    private boolean onlineOnly = false;
    private XmppManager.RoomOccupantListener occupantListener;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_room_members);
        roomJid = getIntent() != null ? getIntent().getStringExtra(EXTRA_ROOM) : null;
        isChannelRoom = com.haligali.messenger.data.ChatStore.isChannel(roomJid);
        findViewById(R.id.back).setOnClickListener(v -> finish());
        emptyView = findViewById(R.id.membersEmpty);
        TextView titleView = findViewById(R.id.membersTitle);
        if (titleView != null && isChannelRoom) {
            titleView.setText(R.string.room_members_title_subscribers);
        }

        RecyclerView rv = findViewById(R.id.membersRv);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new MembersAdapter();
        rv.setAdapter(adapter);

        android.widget.EditText search = findViewById(R.id.memberSearch);
        if (isChannelRoom) search.setHint(R.string.room_members_search_subscribers);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                query = s == null ? "" : s.toString();
                applyFilter();
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        View tabAll = findViewById(R.id.memberTabAll);
        View tabOnline = findViewById(R.id.memberTabOnline);
        if (tabAll != null) tabAll.setOnClickListener(v -> {
            onlineOnly = false;
            applyFilter();
        });
        if (tabOnline != null) tabOnline.setOnClickListener(v -> {
            onlineOnly = true;
            applyFilter();
        });

        View inviteButton = findViewById(R.id.inviteFriends);
        if (inviteButton != null) inviteButton.setOnClickListener(v -> {
            Intent i = new Intent(this, ChannelSettingsActivity.class);
            i.putExtra(ChannelSettingsActivity.EXTRA_JID, roomJid);
            i.putExtra(ChannelSettingsActivity.EXTRA_INVITE, true);
            startActivity(i);
        });

        load();
    }

    @Override protected void onResume() {
        super.onResume();
        try {
            XmppManager xm = XmppManager.get(this);
            if (occupantListener == null) {
                occupantListener = (room, nick) -> {
                    if (room != null && roomJid != null && room.equalsIgnoreCase(roomJid)) {
                        runOnUiThread(this::load);
                    }
                };
            }
            xm.addRoomOccupantListener(occupantListener);
        } catch (Throwable ignored) {}
        load();
    }

    @Override protected void onPause() {
        super.onPause();
        try {
            XmppManager xm = XmppManager.get(this);
            if (occupantListener != null) xm.removeRoomOccupantListener(occupantListener);
        } catch (Throwable ignored) {}
    }

    private void load() {
        new Thread(() -> {
            List<String> adminList = new ArrayList<>();
            Set<String> ownerSet = new HashSet<>();
            Set<String> partSet = new LinkedHashSet<>();
            Set<String> banSet = new LinkedHashSet<>();
            Set<String> pend = new HashSet<>();
            boolean mgr = false;
            String actorRole = "";
            java.util.Map<String, String> roles = new java.util.HashMap<>();
            try {
                XmppManager xmpp = XmppManager.get(this);
                try {
                    for (String j : xmpp.channelOwners(roomJid)) ownerSet.add(j.toLowerCase(Locale.ROOT));
                } catch (Throwable ignored) {}
                try { adminList.addAll(xmpp.channelAdmins(roomJid)); } catch (Throwable ignored) {}
                try {
                    for (String j : xmpp.roomOutcasts(roomJid)) banSet.add(j);
                } catch (Throwable ignored) {}
                Set<String> present = new HashSet<>();
                try {
                    List<String> occ = xmpp.roomOccupantBareJids(roomJid);
                    if (occ != null) for (String j : occ) present.add(j.toLowerCase(Locale.ROOT));
                } catch (Throwable ignored) {}
                // Membership affiliation (getMembers) survives leaving: keep it
                // only as a fallback when the room reports no occupants at all
                // (e.g. a moderated channel where presence is not visible), and
                // always show whoever is actually present right now.
                try {
                    List<String> m = xmpp.channelMembers(roomJid);
                    if (m != null) {
                        if (present.isEmpty()) partSet.addAll(m);
                        else for (String j : m)
                            if (present.contains(j.toLowerCase(Locale.ROOT))) partSet.add(j);
                    }
                } catch (Throwable ignored) {}
                partSet.addAll(present);
                List<String> p = ChannelInviteStore.sent(this, roomJid);
                if (p != null) for (String j : p) pend.add(j.toLowerCase(Locale.ROOT));
                actorRole = xmpp.channelRole(roomJid);
                mgr = Permissions.canKick(actorRole);
                Set<String> targets = new HashSet<>(partSet);
                targets.addAll(adminList);
                targets.addAll(ownerSet);
                for (String target : targets) {
                    roles.put(target.toLowerCase(Locale.ROOT), xmpp.roomMemberRole(roomJid, target));
                }
            } catch (Throwable ignored) {}
            // Banned, owners and admins are not participants even if an old
            // affiliation lingers. The admins section lists owners first
            // (Telegram-style), then plain admins.
            Set<String> adminLower = new HashSet<>();
            for (String j : adminList) adminLower.add(j.toLowerCase(Locale.ROOT));
            adminLower.addAll(ownerSet);
            partSet.removeIf(j -> adminLower.contains(j.toLowerCase(Locale.ROOT))
                    || banSet.contains(j));
            List<String> mergedAdmins = new ArrayList<>();
            for (String j : ownerSet) if (!mergedAdmins.contains(j)) mergedAdmins.add(j);
            for (String j : adminList) {
                boolean seen = false;
                for (String m : mergedAdmins) if (m.equalsIgnoreCase(j)) { seen = true; break; }
                if (!seen) mergedAdmins.add(j);
            }
            final List<String> fAdmins = mergedAdmins;
            final Set<String> fOwners = ownerSet;
            final List<String> fParts = new ArrayList<>(partSet);
            final List<String> fBanned = new ArrayList<>(banSet);
            final Set<String> fPend = pend;
            final boolean fmgr = mgr;
            final String fRole = actorRole;
            runOnUiThread(() -> {
                isMgr = fmgr;
                ownRole = fRole;
                memberRoles.clear(); memberRoles.putAll(roles);
                View invite = findViewById(R.id.inviteFriends);
                if (invite != null) invite.setVisibility(fmgr ? View.VISIBLE : View.GONE);
                com.haligali.messenger.util.DiagLog.i("CHANNEL",
                        "members loaded room=" + roomJid + " owners=" + fOwners.size()
                                + " admins=" + fAdmins.size() + " participants=" + fParts.size()
                                + " banned=" + fBanned.size() + " mgr=" + fmgr);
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
        rows.add(new Header(title));
        rows.addAll(filtered);
    }

    private void applyFilter() {
        rows.clear();
        int totalCount = 0;
        int onlineCount = 0;
        List<String> visibleAdmins = new ArrayList<>();
        for (String j : admins) {
            if (!matches(j)) continue;
            boolean on = isPresenceOnline(j);
            totalCount++;
            if (on) onlineCount++;
            if (!onlineOnly || on) visibleAdmins.add(j);
        }
        addSectionPrepared(getString(R.string.room_section_admins), visibleAdmins);
        // Channel subscribers are private: only managers see the full list.
        if (!(isChannelRoom && !isMgr)) {
            if (isChannelRoom) {
                List<String> subs = new ArrayList<>();
                for (String j : participants) {
                    if (!matches(j)) continue;
                    subs.add(j);
                    totalCount++;
                }
                addSectionPrepared(getString(R.string.room_section_subscribers), subs);
            } else {
                // Discord-style member list: people who are online come first,
                // the rest sit under a separate "Offline" header.
                List<String> online = new ArrayList<>();
                List<String> offline = new ArrayList<>();
                for (String j : participants) {
                    if (!matches(j)) continue;
                    totalCount++;
                    if (isPresenceOnline(j)) {
                        online.add(j);
                        onlineCount++;
                    } else {
                        offline.add(j);
                    }
                }
                addSectionPrepared(getString(R.string.room_section_online), online);
                if (!onlineOnly) addSectionPrepared(getString(R.string.room_section_offline), offline);
            }
            addSection(getString(R.string.room_section_banned), bannedList);
        }
        updateTabs(totalCount, onlineCount);
        if (adapter != null) adapter.notifyDataSetChanged();
        if (emptyView != null) {
            emptyView.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
            emptyView.setText(onlineOnly && !isChannelRoom
                    ? R.string.room_members_none_online : R.string.room_members_empty);
        }
    }

    /** Adds an already filtered section (headers carry the member count). */
    private void addSectionPrepared(String title, List<String> jids) {
        if (jids.isEmpty()) return;
        rows.add(new Header(title));
        rows.addAll(jids);
    }

    /** «Все / В сети» capsule tabs under the search field (groups only). */
    private void updateTabs(int totalCount, int onlineCount) {
        View tabs = findViewById(R.id.memberTabs);
        if (tabs == null) return;
        boolean show = !isChannelRoom && totalCount > 0;
        tabs.setVisibility(show ? View.VISIBLE : View.GONE);
        TextView tabAll = findViewById(R.id.memberTabAll);
        TextView tabOnline = findViewById(R.id.memberTabOnline);
        if (tabAll != null) {
            tabAll.setText(getString(R.string.room_tab_all) + " · " + totalCount);
            tabAll.setSelected(!onlineOnly);
            tabAll.setTextColor(getColor(!onlineOnly
                    ? R.color.hg_primary_text : R.color.text_secondary));
        }
        if (tabOnline != null) {
            tabOnline.setText(getString(R.string.room_tab_online) + " · " + onlineCount);
            tabOnline.setSelected(onlineOnly);
            tabOnline.setTextColor(getColor(onlineOnly
                    ? R.color.hg_primary_text : R.color.text_secondary));
        }
    }

    /** True when presence says the user is online or away (green / amber dot). */
    private boolean isPresenceOnline(String jid) {
        // Presence keys are stored in lowercase; room JIDs may keep another case.
        String st = com.haligali.messenger.data.ChatStore.getStatus(
                jid == null ? "" : jid.toLowerCase(Locale.ROOT));
        return com.haligali.messenger.data.ChatStore.STATUS_ONLINE.equals(st)
                || com.haligali.messenger.data.ChatStore.STATUS_AWAY.equals(st);
    }

    /** Branded confirm dialog (card surface, close X, ghost Cancel + action). */
    private void showConfirmDialog(int titleRes, int messageRes, int okRes,
                                   boolean danger, Runnable onOk) {
        View v = getLayoutInflater().inflate(R.layout.dialog_confirm, null, false);
        ((TextView) v.findViewById(R.id.confirmTitle)).setText(titleRes);
        ((TextView) v.findViewById(R.id.confirmMessage)).setText(messageRes);
        Button ok = v.findViewById(R.id.confirmOk);
        ok.setText(okRes);
        if (danger) {
            ok.setBackgroundResource(R.drawable.bg_modal_button_danger);
            ok.setTextColor(getColor(R.color.hg_danger_text));
        }
        final androidx.appcompat.app.AlertDialog dlg =
                com.haligali.messenger.ui.modal.AppDialogs.builder(this).setView(v).create();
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
            if (onOk != null) onOk.run();
        });
        dlg.show();
        if (dlg.getWindow() != null) {
            int w = (int) (getResources().getDisplayMetrics().widthPixels * 0.9f);
            dlg.getWindow().setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void confirmKick(String jid) {
        String own = XmppManager.get(this).ownBareJid();
        if (own != null && own.equalsIgnoreCase(jid)) return;
        showConfirmDialog(R.string.room_member_kick, R.string.room_member_kick_confirm,
                R.string.room_member_kick, true, () -> {
                    new Thread(() -> {
                        boolean ok = XmppManager.get(this).kickRoomMember(roomJid, jid);
                        runOnUiThread(() -> moderationFinished(ok));
                    }, "member-kick").start();
                });
    }

    private void confirmBan(String jid) {
        showConfirmDialog(R.string.room_member_ban, R.string.room_member_ban_confirm,
                R.string.room_member_ban, true, () -> new Thread(() -> {
                    boolean ok = XmppManager.get(this).banRoomMember(roomJid, jid);
                    runOnUiThread(() -> moderationFinished(ok));
                }, "member-ban").start());
    }

    private void moderationFinished(boolean ok) {
        if (isFinishing() || isDestroyed()) return;
        android.widget.Toast.makeText(this, ok ? R.string.room_member_moderation_done
                : R.string.room_member_kick_failed, android.widget.Toast.LENGTH_SHORT).show();
        if (ok) load();
    }

    private void showMemberActions(String jid) {
        if (banned.contains(jid.toLowerCase(Locale.ROOT))) {
            if (Permissions.canBan(ownRole)) confirmUnban(jid);
            else openProfile(jid);
            return;
        }
        String target = memberRoles.get(jid.toLowerCase(Locale.ROOT));
        if (!Permissions.canModerateTarget(ownRole, target)) {
            openProfile(jid);
            return;
        }
        List<String> labels = new ArrayList<>();
        labels.add(getString(R.string.room_member_kick));
        if (Permissions.canBan(ownRole)) labels.add(getString(R.string.room_member_ban));
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(XmppManager.displayName(jid))
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    if (which == 0) confirmKick(jid);
                    else confirmBan(jid);
                }).show();
    }

    private void confirmUnban(String jid) {
        showConfirmDialog(R.string.room_member_unban, R.string.room_member_unban_confirm,
                R.string.room_member_unban, false, () -> {
                    new Thread(() -> {
                        boolean ok = XmppManager.get(this).unbanRoomUser(roomJid, jid);
                        runOnUiThread(() -> moderationFinished(ok));
                    }, "member-unban").start();
                });
    }

    private void showMuteMenu(String jid) {
        String[] items = {getString(R.string.room_member_mute), getString(R.string.room_member_unmute)};
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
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
            return rows.get(pos) instanceof Header ? TYPE_HEADER : TYPE_MEMBER;
        }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int vt) {
            if (vt == TYPE_HEADER) {
                TextView tv = new TextView(RoomMembersActivity.this);
                tv.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                tv.setPadding(dp(16), dp(14), dp(16), dp(8));
                // Section strip: a surface bar with a muted label and a
                // member count, so administrators/participants/banned read
                // as separate blocks instead of one continuous text list.
                tv.setBackgroundColor(getColor(R.color.hg_surface_2));
                tv.setTextColor(getColor(R.color.text_secondary));
                tv.setTextSize(13);
                com.haligali.messenger.util.FontPrefs.applyStyle(tv, android.graphics.Typeface.BOLD);
                tv.setLetterSpacing(0.06f);
                return new Holder(tv, null, null, null, null, null);
            }
            LinearLayout row = new LinearLayout(RoomMembersActivity.this);
            row.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackgroundResource(android.R.drawable.list_selector_background);
            LinearLayout inner = new LinearLayout(RoomMembersActivity.this);
            inner.setOrientation(LinearLayout.HORIZONTAL);
            inner.setGravity(android.view.Gravity.CENTER_VERTICAL);
            inner.setPadding(dp(16), dp(10), dp(16), dp(10));
            // Avatar plus a Discord-style presence dot in its bottom-right corner.
            FrameLayout avatarBox = new FrameLayout(RoomMembersActivity.this);
            avatarBox.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
            TextView avatar = new TextView(RoomMembersActivity.this);
            avatar.setLayoutParams(new FrameLayout.LayoutParams(dp(40), dp(40)));
            avatar.setBackgroundResource(R.drawable.avatar_bg);
            avatar.setGravity(android.view.Gravity.CENTER);
            avatar.setTextColor(getColor(R.color.white));
            avatar.setTextSize(16);
            com.haligali.messenger.util.FontPrefs.applyStyle(avatar, android.graphics.Typeface.BOLD);
            avatarBox.addView(avatar);
            ImageView dot = new ImageView(RoomMembersActivity.this);
            FrameLayout.LayoutParams dotLp = new FrameLayout.LayoutParams(dp(12), dp(12),
                    android.view.Gravity.BOTTOM | android.view.Gravity.END);
            dot.setLayoutParams(dotLp);
            dot.setImageResource(R.drawable.status_online);
            dot.setVisibility(View.GONE);
            avatarBox.addView(dot);
            inner.addView(avatarBox);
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
            name.setMaxWidth(dp(230));
            LinearLayout nameRow = new LinearLayout(RoomMembersActivity.this);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
            nameRow.addView(name);
            TextView badge = new TextView(RoomMembersActivity.this);
            LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            badgeLp.setMarginStart(dp(8));
            badge.setLayoutParams(badgeLp);
            badge.setBackgroundResource(R.drawable.bg_role_badge);
            badge.setPadding(dp(6), dp(1), dp(6), dp(1));
            badge.setTextSize(11);
            badge.setSingleLine(true);
            badge.setVisibility(View.GONE);
            com.haligali.messenger.util.FontPrefs.applyStyle(badge, android.graphics.Typeface.BOLD);
            nameRow.addView(badge);
            texts.addView(nameRow);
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
            return new Holder(row, name, mark, avatar, dot, badge);
        }

        @Override public void onBindViewHolder(Holder h, int pos) {
            Object row = rows.get(pos);
            if (row instanceof Header) {
                int count = 0;
                for (int i = pos + 1; i < rows.size() && !(rows.get(i) instanceof Header); i++) count++;
                ((TextView) h.row).setText(
                        ((Header) row).title.toUpperCase(Locale.getDefault()) + "  ·  " + count);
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
            int badgeLabel = 0;
            int badgeBg = 0;
            int badgeFg = 0;
            if (banned.contains(lower)) {
                badgeLabel = R.string.room_member_banned_label;
                badgeBg = R.color.hg_danger_container;
                badgeFg = R.color.hg_danger_text;
            } else if (owners.contains(lower)) {
                badgeLabel = R.string.room_owner_label;
                badgeBg = R.color.role_owner_bg;
                badgeFg = R.color.role_owner_text;
            } else if (adminsContains(lower)) {
                badgeLabel = R.string.room_admin_label;
                badgeBg = R.color.hg_primary_container;
                badgeFg = R.color.hg_primary_text;
            } else if (Permissions.MODERATOR.equals(memberRoles.get(lower))) {
                badgeLabel = R.string.tag_moderator;
                badgeBg = R.color.hg_tag_chat_bg;
                badgeFg = R.color.hg_tag_chat_text;
            }
            if (badgeLabel == 0 && pending.contains(lower)) {
                mark = "  ·  " + getString(R.string.channel_invited);
            }
            if (h.badge != null) {
                if (badgeLabel == 0) {
                    h.badge.setVisibility(View.GONE);
                } else {
                    h.badge.setText(badgeLabel);
                    h.badge.setTextColor(getColor(badgeFg));
                    h.badge.setBackgroundTintList(
                            android.content.res.ColorStateList.valueOf(getColor(badgeBg)));
                    h.badge.setVisibility(View.VISIBLE);
                }
            }
            String local = lower.contains("@") ? lower.substring(0, lower.indexOf('@')) : lower;
            h.mark.setText("@" + local + mark);
            h.mark.setTextColor(getColor(R.color.text_secondary));
            if (h.dot != null) {
                String presence = com.haligali.messenger.data.ChatStore.getStatus(lower);
                if (com.haligali.messenger.data.ChatStore.STATUS_ONLINE.equals(presence)) {
                    h.dot.setImageResource(R.drawable.status_online);
                    h.dot.setVisibility(View.VISIBLE);
                } else if (com.haligali.messenger.data.ChatStore.STATUS_AWAY.equals(presence)) {
                    h.dot.setImageResource(R.drawable.status_away);
                    h.dot.setVisibility(View.VISIBLE);
                } else {
                    h.dot.setVisibility(View.GONE);
                }
            }
            if (isMgr) {
                h.row.setOnClickListener(v -> {
                    showMemberActions(jid);
                });
                h.row.setOnLongClickListener(v -> {
                    if (banned.contains(lower)
                            || !Permissions.canModerateTarget(ownRole, memberRoles.get(lower))) return false;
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
            final ImageView dot; final TextView badge;
            Holder(View r, TextView n, TextView m, TextView a, ImageView d, TextView b) {
                super(r); row = r; name = n; mark = m; avatar = a; dot = d; badge = b;
            }
        }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
}
