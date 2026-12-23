package com.haligali.messenger.ui;

import androidx.annotation.NonNull;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.CommunityStore;
import com.haligali.messenger.util.Permissions;
import com.haligali.messenger.util.SpaceCloudSync;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class CommunityMembersActivity extends BaseActivity {
    public static final String EXTRA_COMMUNITY_ID = "communityId";

    @NonNull public static Intent intent(@NonNull android.content.Context ctx, @NonNull String communityId) {
        Intent i = new Intent(ctx, CommunityMembersActivity.class);
        i.putExtra(EXTRA_COMMUNITY_ID, communityId);
        return i;
    }

    private String communityId;
    private final List<String> members = new ArrayList<>();
    private final List<String> filtered = new ArrayList<>();
    private MembersAdapter adapter;
    private TextView emptyView;
    private String query = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_community_members);
        communityId = getIntent() != null ? getIntent().getStringExtra(EXTRA_COMMUNITY_ID) : null;
        if (communityId == null) { finish(); return; }

        findViewById(R.id.back).setOnClickListener(v -> finish());
        emptyView = findViewById(R.id.membersEmpty);
        TextView title = findViewById(R.id.membersTitle);
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (title != null && cm != null) {
            title.setText(getString(R.string.community_members_title_n, cm.members.size()));
        }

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

        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        load();
    }

    private void load() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        members.clear();
        List<String> m = new ArrayList<>(cm.members);
        if (m.isEmpty() && cm.owner != null) m.add(cm.owner);
        members.addAll(m);
        applyFilter();
        TextView title = findViewById(R.id.membersTitle);
        if (title != null) title.setText(getString(R.string.community_members_title_n, members.size()));
    }

    private boolean matches(String member) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return true;
        String local = XmppManager.displayName(member);
        return member.toLowerCase(Locale.ROOT).contains(needle)
                || (local != null && local.toLowerCase(Locale.ROOT).contains(needle));
    }

    private void applyFilter() {
        filtered.clear();
        for (String m : members) if (matches(m)) filtered.add(m);
        if (adapter != null) adapter.notifyDataSetChanged();
        if (emptyView != null) emptyView.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private boolean isOwner(CommunityStore.Community cm) {
        if (cm == null) return false;
        if (cm.slug == null || cm.slug.isEmpty()) return true;
        String me = XmppManager.get(this).ownBareJid();
        return cm.owner != null && me != null && cm.owner.equalsIgnoreCase(me);
    }

    private boolean canEditSpace(CommunityStore.Community cm) {
        if (cm == null) return false;
        if (cm.slug == null || cm.slug.isEmpty()) return true;
        String me = XmppManager.get(this).ownBareJid();
        return Permissions.canKick(CommunityStore.roleOf(cm, me));
    }

    private void showMemberActions(CommunityStore.Community cm, String target, String display, boolean targetAdmin) {
        final boolean owner = isOwner(cm);
        final String actorRole = CommunityStore.roleOf(cm, XmppManager.get(this).ownBareJid());
        final String targetRole = CommunityStore.roleOf(cm, target);
        if (!Permissions.canModerateTarget(actorRole, targetRole)) return;
        final List<Integer> actions = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        if (owner) {
            actions.add(1);
            labels.add(getString(targetAdmin ? R.string.community_revoke_admin : R.string.community_make_admin));
            actions.add(5);
            labels.add(getString(Permissions.MODERATOR.equals(targetRole)
                    ? R.string.community_revoke_moderator : R.string.community_make_moderator));
            actions.add(2);
            labels.add(getString(R.string.community_transfer_owner));
        }
        if (Permissions.canKick(actorRole)) {
            actions.add(3);
            labels.add(getString(R.string.community_remove_member));
        }
        if (Permissions.canBan(actorRole)) {
            actions.add(4);
            labels.add(getString(R.string.community_ban_member));
        }
        if (labels.isEmpty()) return;
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(display == null || display.isEmpty() ? target : display)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    int action = actions.get(which);
                    if (action == 1) {
                        String role = targetAdmin ? "member" : "admin";
                        memberAction(target, role, null);
                    } else if (action == 5) {
                        memberAction(target, Permissions.MODERATOR.equals(targetRole) ? "member" : "moderator", null);
                    } else if (action == 2) {
                        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                                .setTitle(R.string.community_transfer_owner)
                                .setMessage(getString(R.string.community_transfer_confirm,
                                        cm.name, display == null ? target : display))
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.community_transfer_owner,
                                        (dd, w) -> memberAction(target, null, "transfer"))
                                .show();
                    } else if (action == 3) {
                        memberAction(target, null, "remove");
                    } else if (action == 4) {
                        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                                .setTitle(R.string.community_ban_member)
                                .setMessage(getString(R.string.community_ban_confirm, cm.name,
                                        display == null || display.isEmpty() ? target : display))
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.community_ban_member,
                                        (dd, w) -> memberAction(target, null, "ban"))
                                .show();
                    }
                })
                .show();
    }

    private void memberAction(String target, String role, String kind) {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null || cm.slug == null) return;
        final String slug = cm.slug;
        new Thread(() -> {
            CommunityStore.Community updated;
            if (role != null) {
                updated = SpaceCloudSync.setMemberRole(getApplicationContext(), slug, target, role);
            } else if ("transfer".equals(kind)) {
                updated = SpaceCloudSync.transferOwnership(getApplicationContext(), slug, target);
            } else if ("remove".equals(kind)) {
                updated = SpaceCloudSync.removeMember(getApplicationContext(), slug, target);
            } else if ("ban".equals(kind)) {
                updated = SpaceCloudSync.banMember(getApplicationContext(), slug, target);
            } else {
                updated = null;
            }
            final boolean ok = updated != null;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!ok) {
                    Toast.makeText(this, R.string.community_member_action_failed,
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if ("ban".equals(kind)) {
                    Toast.makeText(this, R.string.community_ban_done, Toast.LENGTH_SHORT).show();
                }
                load();
            });
        }, "space-member-action").start();
    }

    private boolean containsIgnoreCase(List<String> list, String value) {
        if (list == null || value == null) return false;
        for (String item : list) if (value.equalsIgnoreCase(item)) return true;
        return false;
    }

    private class MembersAdapter extends RecyclerView.Adapter<MembersAdapter.Holder> {
        @Override public int getItemCount() { return filtered.size(); }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int vt) {
            android.widget.LinearLayout row = new android.widget.LinearLayout(CommunityMembersActivity.this);
            row.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOrientation(android.widget.LinearLayout.VERTICAL);
            android.widget.LinearLayout inner = new android.widget.LinearLayout(CommunityMembersActivity.this);
            inner.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            inner.setGravity(android.view.Gravity.CENTER_VERTICAL);
            inner.setPadding(dp(16), dp(10), dp(16), dp(10));
            android.widget.FrameLayout avatarBox = new android.widget.FrameLayout(CommunityMembersActivity.this);
            avatarBox.setLayoutParams(new android.widget.LinearLayout.LayoutParams(dp(40), dp(40)));
            avatarBox.setBackgroundResource(R.drawable.avatar_bg);
            TextView avatar = new TextView(CommunityMembersActivity.this);
            avatar.setLayoutParams(new android.widget.FrameLayout.LayoutParams(dp(40), dp(40)));
            avatar.setGravity(android.view.Gravity.CENTER);
            avatar.setTextColor(getColor(R.color.white));
            avatar.setTextSize(16);
            avatar.setTypeface(null, android.graphics.Typeface.BOLD);
            ImageView avatarPhoto = new ImageView(CommunityMembersActivity.this);
            avatarPhoto.setLayoutParams(new android.widget.FrameLayout.LayoutParams(dp(40), dp(40)));
            avatarPhoto.setScaleType(ImageView.ScaleType.CENTER_CROP);
            avatarPhoto.setVisibility(View.GONE);
            avatarBox.addView(avatar);
            avatarBox.addView(avatarPhoto);
            inner.addView(avatarBox);
            android.widget.LinearLayout texts = new android.widget.LinearLayout(CommunityMembersActivity.this);
            texts.setOrientation(android.widget.LinearLayout.VERTICAL);
            android.widget.LinearLayout.LayoutParams textsLp = new android.widget.LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textsLp.setMarginStart(dp(12));
            texts.setLayoutParams(textsLp);
            TextView name = new TextView(CommunityMembersActivity.this);
            name.setTextColor(getColor(R.color.text_primary));
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(name);
            TextView mark = new TextView(CommunityMembersActivity.this);
            mark.setTextColor(getColor(R.color.text_secondary));
            mark.setTextSize(13);
            mark.setSingleLine(true);
            mark.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(mark);
            inner.addView(texts);
            row.addView(inner);
            View divider = new View(CommunityMembersActivity.this);
            android.widget.LinearLayout.LayoutParams divLp = new android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            divLp.setMarginStart(dp(68));
            divider.setLayoutParams(divLp);
            divider.setBackgroundColor(com.haligali.messenger.util.ThemeColors.surface3(divider.getContext()));
            row.addView(divider);
            return new Holder(row, name, mark, avatar, avatarPhoto);
        }

        @Override public void onBindViewHolder(Holder h, int pos) {
            final String member = filtered.get(pos);
            CommunityStore.Community cm = CommunityStore.get(CommunityMembersActivity.this, communityId);
            String local = XmppManager.displayName(member);
            String roleRes = (cm != null && cm.owner != null && member.equalsIgnoreCase(cm.owner))
                    ? getString(R.string.community_role_owner)
                    : (cm != null && (cm.admins.contains(member) || containsIgnoreCase(cm.admins, member))
                    ? getString(R.string.community_role_admin)
                    : containsIgnoreCase(cm == null ? null : cm.moderators, member)
                    ? getString(R.string.tag_moderator) : getString(R.string.community_role_member));
            h.name.setText(local == null || local.isEmpty() ? member : local);
            if (h.avatar != null && h.avatarPhoto != null) {
                String seed = (local == null || local.isEmpty()) ? member : local;
                h.avatar.setText(seed.substring(0, 1).toUpperCase(Locale.getDefault()));
                android.graphics.Bitmap bmp = AvatarStore.load(CommunityMembersActivity.this, member);
                int sys = AvatarStore.systemBotAvatarRes(member);
                if (bmp != null) {
                    h.avatarPhoto.setImageBitmap(bmp);
                    h.avatarPhoto.setVisibility(View.VISIBLE);
                    h.avatar.setVisibility(View.GONE);
                } else if (sys != 0) {
                    h.avatarPhoto.setImageResource(sys);
                    h.avatarPhoto.setVisibility(View.VISIBLE);
                    h.avatar.setVisibility(View.GONE);
                } else {
                    h.avatarPhoto.setVisibility(View.GONE);
                    h.avatar.setVisibility(View.VISIBLE);
                    try { XmppManager.get(CommunityMembersActivity.this).fetchAvatar(member); } catch (Throwable ignored) {}
                }
            }
            h.mark.setText(roleRes);
            boolean self = false;
            String me = XmppManager.get(CommunityMembersActivity.this).ownBareJid();
            if (me != null && member.equalsIgnoreCase(me)) self = true;
            boolean targetAdmin = cm != null && containsIgnoreCase(cm.admins, member);
            boolean isTargetOwner = cm != null && cm.owner != null && member.equalsIgnoreCase(cm.owner);
            boolean canEdit = canEditSpace(cm);
            boolean canAct = canEdit && !self && !isTargetOwner && Permissions.canModerateTarget(
                    CommunityStore.roleOf(cm, me), CommunityStore.roleOf(cm, member));
            if (canAct && cm != null) {
                final CommunityStore.Community cmf = cm;
                final boolean targetAdminF = targetAdmin;
                h.row.setOnClickListener(v -> showMemberActions(cmf, member,
                        local == null || local.isEmpty() ? member : local, targetAdminF));
            } else {
                h.row.setOnClickListener(v -> {
                    Intent i = new Intent(CommunityMembersActivity.this, ProfileActivity.class);
                    i.putExtra(ProfileActivity.EXTRA_JID, member);
                    i.putExtra(ProfileActivity.EXTRA_TITLE, local == null || local.isEmpty() ? member : local);
                    startActivity(i);
                });
            }
        }

        class Holder extends RecyclerView.ViewHolder {
            final View row; final TextView name; final TextView mark; final TextView avatar;
            final ImageView avatarPhoto;
            Holder(View r, TextView n, TextView m, TextView a, ImageView ap) {
                super(r); row = r; name = n; mark = m; avatar = a; avatarPhoto = ap;
            }
        }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
}

