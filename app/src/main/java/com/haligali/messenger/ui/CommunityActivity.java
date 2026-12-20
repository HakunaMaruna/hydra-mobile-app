package com.haligali.messenger.ui;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.CommunityStore;

import java.util.ArrayList;
import java.util.List;

/** One space: its chats, drawn exactly like the chats tab, plus add/remove. */
public class CommunityActivity extends AppCompatActivity {

    private static final String EXTRA_ID = "communityId";

    private String communityId;
    private ListView list;
    private TextView empty;
    private TextView title;
    private TextView description;
    private ImageButton addChatButton;
    private ImageButton shareSpaceButton;
    private ImageButton settingsButton;
    private ChatAdapter adapter;
    private final List<Conversation> chats = new ArrayList<>();
    /** Audience sizes for channel/group rows, like in the chats tab. */
    private final java.util.Map<String, Integer> memberCounts = new java.util.HashMap<>();
    private volatile boolean memberCountsFetching;
    private volatile boolean sharedSyncing;

    public static Intent intent(Context ctx, String communityId) {
        Intent i = new Intent(ctx, CommunityActivity.class);
        i.putExtra(EXTRA_ID, communityId);
        return i;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_community);

        communityId = getIntent().getStringExtra(EXTRA_ID);
        if (communityId == null) { finish(); return; }

        findViewById(R.id.back).setOnClickListener(v -> finish());
        title = findViewById(R.id.communityTitle);
        description = findViewById(R.id.communityDescription);
        list = findViewById(R.id.communityChats);
        empty = findViewById(R.id.communityEmpty);

        shareSpaceButton = findViewById(R.id.shareSpace);
        if (shareSpaceButton != null) shareSpaceButton.setOnClickListener(v -> showShareDialog());
        settingsButton = findViewById(R.id.spaceSettings);
        if (settingsButton != null) settingsButton.setOnClickListener(v -> showSettingsDialog());
        addChatButton = findViewById(R.id.addChat);
        if (addChatButton != null) addChatButton.setOnClickListener(v ->
                startActivity(CommunityAddChatsActivity.intent(this, communityId)));

        adapter = new ChatAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= chats.size()) return;
            Conversation c = chats.get(position);
            Intent open = new Intent(this, ChatKitChatActivity.class);
            open.putExtra(ChatKitChatActivity.EXTRA_PEER, c.peer);
            open.putExtra(ChatKitChatActivity.EXTRA_TITLE,
                    c.title == null || c.title.isEmpty() ? c.peer : c.title);
            startActivity(open);
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= chats.size()) return true;
            CommunityStore.Community current = CommunityStore.get(this, communityId);
            if (!canEditSpace(current)) return true;
            Conversation c = chats.get(position);
            com.haligali.messenger.ui.modal.ModalUi.showListPicker(this, list,
                    getString(R.string.community_add_chat), java.util.Collections.singletonList(
                            getString(R.string.community_remove)), which -> {
                                CommunityStore.removePeer(this, communityId, c.peer);
                                Toast.makeText(this, R.string.community_remove, Toast.LENGTH_SHORT).show();
                                refresh();
                            });
            return true;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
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
        if (isOwner(cm)) return true;
        String me = XmppManager.get(this).ownBareJid();
        if (me == null) return false;
        for (String admin : cm.admins) {
            if (admin != null && admin.equalsIgnoreCase(me)) return true;
        }
        return false;
    }

    private void syncSharedIfOwner(CommunityStore.Community cm) {
        if (cm == null || cm.slug == null || cm.slug.isEmpty() || sharedSyncing || !canEditSpace(cm)) return;
        sharedSyncing = true;
        new Thread(() -> {
            try {
                com.haligali.messenger.util.SpaceCloudSync.publish(
                        getApplicationContext(), cm, cm.slug, cm.visibility);
            } catch (Throwable ignored) {
            } finally {
                sharedSyncing = false;
            }
        }, "space-sync-owner").start();
    }

    private void showShareDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        View content = getLayoutInflater().inflate(R.layout.dialog_community_share, null, false);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content).create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(
                content.findViewById(R.id.communityShareHeader), dialog::dismiss);
        android.widget.EditText slugInput = content.findViewById(R.id.communityShareSlug);
        android.widget.RadioGroup visibility = content.findViewById(R.id.communityShareVisibility);
        TextView save = content.findViewById(R.id.communityShareSave);
        TextView rotate = content.findViewById(R.id.communityShareRotate);
        String suggested = cm.slug == null || cm.slug.isEmpty()
                ? null : com.haligali.messenger.util.Usernames.spaceSlug(cm.slug);
        if (suggested == null || suggested.isEmpty()) {
            suggested = com.haligali.messenger.util.Usernames.spaceSlug(cm.name);
            if (suggested.isEmpty()) {
                String fallback = cm.id.replaceAll("[^A-Za-z0-9]", "").toLowerCase(java.util.Locale.ROOT);
                if (fallback.length() > 12) fallback = fallback.substring(0, 12);
                suggested = com.haligali.messenger.util.Usernames.spaceSlug("space_" + fallback);
            }
            if (suggested.isEmpty()) suggested = "my_space";
        }
        slugInput.setText(suggested);
        if (cm.slug != null && !cm.slug.isEmpty()) slugInput.setEnabled(false);
        ((android.widget.RadioButton) content.findViewById(R.id.communitySharePublic))
                .setChecked("public".equals(cm.visibility));
        ((android.widget.RadioButton) content.findViewById(R.id.communitySharePrivate))
                .setChecked(!"public".equals(cm.visibility));
        rotate.setVisibility(cm.slug != null && "private".equals(cm.visibility) ? View.VISIBLE : View.GONE);
        visibility.setOnCheckedChangeListener((group, checkedId) ->
                rotate.setVisibility(cm.slug != null && checkedId == R.id.communitySharePrivate
                        ? View.VISIBLE : View.GONE));
        rotate.setOnClickListener(v -> {
            String slug = slugInput.getText() == null ? "" : slugInput.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            if (!slug.equalsIgnoreCase(cm.slug == null ? "" : cm.slug)) return;
            rotate.setEnabled(false);
            new Thread(() -> {
                String token = com.haligali.messenger.util.SpaceCloudSync.rotateInvite(
                        getApplicationContext(), slug);
                final String link = token == null ? null
                        : com.haligali.messenger.util.SpaceCloudSync.webLink(slug, token);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (link == null) {
                        rotate.setEnabled(true);
                        Toast.makeText(this, R.string.community_share_failed, Toast.LENGTH_LONG).show();
                        return;
                    }
                    dialog.dismiss();
                    android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("Hydra space", link));
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, link);
                    startActivity(Intent.createChooser(send, getString(R.string.community_share_title)));
                    Toast.makeText(this, R.string.community_share_copied, Toast.LENGTH_SHORT).show();
                });
            }, "space-invite-rotate").start();
        });
        save.setOnClickListener(v -> {
            String rawSlug = slugInput.getText() == null ? "" : slugInput.getText().toString().trim().toLowerCase(java.util.Locale.ROOT);
            final String slug = com.haligali.messenger.util.Usernames.spaceSlug(rawSlug);
            if (!com.haligali.messenger.util.Usernames.isValidSpaceSlug(slug)) {
                slugInput.setError(getString(R.string.community_share_alias_hint));
                return;
            }
            String mode = visibility.getCheckedRadioButtonId() == R.id.communitySharePublic
                    ? "public" : "private";
            save.setEnabled(false);
            new Thread(() -> {
                org.json.JSONObject response = com.haligali.messenger.util.SpaceCloudSync
                        .publish(getApplicationContext(), cm, slug, mode);
                String token = response == null ? null : response.optString("inviteToken", "");
                if (response != null && "private".equals(mode)
                        && (token == null || token.isEmpty())
                        && (cm.inviteToken == null || cm.inviteToken.isEmpty())) {
                    token = com.haligali.messenger.util.SpaceCloudSync.rotateInvite(
                            getApplicationContext(), slug);
                }
                final String link = response == null ? null
                        : com.haligali.messenger.util.SpaceCloudSync.webLink(slug,
                                "private".equals(mode) ? (token == null || token.isEmpty() ? cm.inviteToken : token) : null);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (link == null || ("private".equals(mode) && !link.contains("?t="))) {
                        save.setEnabled(true);
                        Toast.makeText(this, R.string.community_share_failed, Toast.LENGTH_LONG).show();
                        return;
                    }
                    dialog.dismiss();
                    android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("Hydra space", link));
                    Toast.makeText(this, getString(R.string.community_share_copied) + " · @" + slug,
                            Toast.LENGTH_SHORT).show();
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, link);
                    startActivity(Intent.createChooser(send, getString(R.string.community_share_title)));
                    refresh();
                });
            }, "space-share").start();
        });
        dialog.show();
    }

    private void showSettingsDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        View content = getLayoutInflater().inflate(R.layout.dialog_community_settings, null, false);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content).create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(
                content.findViewById(R.id.communitySettingsHeader), dialog::dismiss);
        android.widget.EditText name = content.findViewById(R.id.communitySettingsName);
        android.widget.EditText desc = content.findViewById(R.id.communitySettingsDescription);
        TextView members = content.findViewById(R.id.communitySettingsMembers);
        TextView save = content.findViewById(R.id.communitySettingsSave);
        TextView share = content.findViewById(R.id.communitySettingsShare);
        TextView remove = content.findViewById(R.id.communitySettingsRemove);
        name.setText(cm.name);
        desc.setText(cm.description == null ? "" : cm.description);
        members.setText(getString(R.string.community_members_title_n, cm.members.size()));
        boolean owner = isOwner(cm);
        boolean canEdit = canEditSpace(cm);
        name.setEnabled(canEdit);
        desc.setEnabled(canEdit);
        save.setVisibility(canEdit ? View.VISIBLE : View.GONE);
        share.setVisibility(canEdit ? View.VISIBLE : View.GONE);
        remove.setText(owner ? R.string.community_delete : R.string.community_leave);
        members.setOnClickListener(v -> {
            dialog.dismiss();
            showMembersDialog();
        });
        save.setOnClickListener(v -> {
            String value = name.getText() == null ? "" : name.getText().toString().trim();
            if (value.isEmpty()) {
                name.setError(getString(R.string.community_name_hint));
                return;
            }
            String descriptionValue = desc.getText() == null ? "" : desc.getText().toString().trim();
            CommunityStore.rename(this, communityId, value);
            CommunityStore.setDescription(this, communityId, descriptionValue);
            CommunityStore.Community updated = CommunityStore.get(this, communityId);
            if (updated != null && updated.slug != null && canEditSpace(updated)) {
                sharedSyncing = true;
                new Thread(() -> {
                    try {
                        com.haligali.messenger.util.SpaceCloudSync.publish(
                                getApplicationContext(), updated, updated.slug, updated.visibility);
                    } catch (Throwable ignored) {
                    } finally {
                        sharedSyncing = false;
                    }
                }, "space-settings-sync").start();
            }
            dialog.dismiss();
            refresh();
        });
        share.setOnClickListener(v -> {
            dialog.dismiss();
            showShareDialog();
        });
        remove.setOnClickListener(v -> {
            dialog.dismiss();
            confirmDeleteOrLeave(cm);
        });
        dialog.show();
    }

    private void showMembersDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        final java.util.List<String> members = new java.util.ArrayList<>(cm.members);
        if (members.isEmpty() && cm.owner != null) members.add(cm.owner);
        final String me = XmppManager.get(this).ownBareJid();
        final boolean owner = isOwner(cm);
        final boolean canEdit = canEditSpace(cm);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(12);
        box.setPadding(pad, dp(8), pad, dp(8));
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(box);
        for (final String member : members) {
            String local = XmppManager.displayName(member);
            String roleRes = member.equalsIgnoreCase(cm.owner) ? getString(R.string.community_role_owner)
                    : cm.admins.contains(member) || containsIgnoreCase(cm.admins, member)
                    ? getString(R.string.community_role_admin) : getString(R.string.community_role_member);
            android.widget.TextView row = new android.widget.TextView(this);
            row.setText((local == null || local.isEmpty() ? member : local) + " · " + roleRes);
            row.setTextSize(15f);
            row.setPadding(pad, dp(12), pad, dp(12));
            row.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
            boolean self = me != null && member.equalsIgnoreCase(me);
            boolean targetAdmin = containsIgnoreCase(cm.admins, member);
            boolean isTargetOwner = cm.owner != null && member.equalsIgnoreCase(cm.owner);
            boolean canAct = canEdit && !self && !isTargetOwner
                    && (owner || !targetAdmin);
            if (canAct) {
                final String target = member;
                row.setClickable(true);
                row.setFocusable(true);
                row.setForeground(this.getResources().getDrawable(R.drawable.tab_ripple, getTheme()));
                row.setOnClickListener(v -> showMemberActions(cm, target, local, targetAdmin));
            }
            box.addView(row);
        }
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(getString(R.string.community_members_title_n, members.size()))
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.show();
    }

    private static boolean containsIgnoreCase(java.util.List<String> list, String value) {
        if (list == null || value == null) return false;
        for (String item : list) if (value.equalsIgnoreCase(item)) return true;
        return false;
    }

    private void showMemberActions(CommunityStore.Community cm, String target,
                                   String display, boolean targetAdmin) {
        final boolean owner = isOwner(cm);
        final java.util.List<Integer> actions = new java.util.ArrayList<>();
        final java.util.List<String> labels = new java.util.ArrayList<>();
        if (owner) {
            actions.add(1);
            labels.add(getString(targetAdmin ? R.string.community_revoke_admin : R.string.community_make_admin));
            actions.add(2);
            labels.add(getString(R.string.community_transfer_owner));
        }
        if (owner || !targetAdmin) {
            actions.add(3);
            labels.add(getString(R.string.community_remove_member));
        }
        if (labels.isEmpty()) return;
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(display == null || display.isEmpty() ? target : display)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    int action = actions.get(which);
                    if (action == 1) {
                        String role = targetAdmin ? "member" : "admin";
                        memberAction("space-role", target, role, null);
                    } else if (action == 2) {
                        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                                .setTitle(R.string.community_transfer_owner)
                                .setMessage(getString(R.string.community_transfer_confirm,
                                        cm.name, display == null ? target : display))
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.community_transfer_owner,
                                        (dd, w) -> memberAction("space-transfer", target, null, "transfer"))
                                .show();
                    } else if (action == 3) {
                        memberAction("space-remove-member", target, null, "remove");
                    }
                })
                .show();
    }

    private void memberAction(String threadName, String target, String role, String kind) {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null || cm.slug == null) return;
        final String slug = cm.slug;
        new Thread(() -> {
            CommunityStore.Community updated;
            if (role != null) {
                updated = com.haligali.messenger.util.SpaceCloudSync.setMemberRole(
                        getApplicationContext(), slug, target, role);
            } else if ("transfer".equals(kind)) {
                updated = com.haligali.messenger.util.SpaceCloudSync.transferOwnership(
                        getApplicationContext(), slug, target);
            } else if ("remove".equals(kind)) {
                updated = com.haligali.messenger.util.SpaceCloudSync.removeMember(
                        getApplicationContext(), slug, target);
            } else {
                updated = null;
            }
            final boolean ok = updated != null;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!ok) {
                    Toast.makeText(this, R.string.community_member_action_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                refresh();
                showMembersDialog();
            });
        }, threadName).start();
    }

    private void confirmDeleteOrLeave(CommunityStore.Community cm) {
        boolean shared = cm.slug != null && !cm.slug.isEmpty();
        boolean owner = isOwner(cm);
        int message = shared ? R.string.community_delete_shared_confirm : R.string.community_delete_confirm;
        int title = !shared ? R.string.community_delete
                : owner ? R.string.community_delete_shared : R.string.community_leave;
        int positive = !shared ? R.string.community_delete
                : owner ? R.string.community_delete_shared : R.string.community_leave;
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(title)
                .setMessage(getString(message, cm.name))
                .setPositiveButton(positive, (d, w) -> {
                    if (!shared) {
                        CommunityStore.delete(this, cm.id);
                        finish();
                        return;
                    }
                    new Thread(() -> {
                        boolean ok = owner
                                ? com.haligali.messenger.util.SpaceCloudSync.removeFromServer(getApplicationContext(), cm.slug)
                                : com.haligali.messenger.util.SpaceCloudSync.leave(getApplicationContext(), cm.slug);
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (!ok) {
                                Toast.makeText(this, R.string.community_share_failed, Toast.LENGTH_LONG).show();
                                return;
                            }
                            CommunityStore.delete(this, cm.id);
                            finish();
                        });
                    }, "space-settings-remove").start();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void refresh() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) { finish(); return; }
        if (title != null) title.setText(cm.name);
        if (description != null) {
            String desc = cm.description == null ? "" : cm.description.trim();
            description.setText(desc);
            description.setVisibility(desc.isEmpty() ? View.GONE : View.VISIBLE);
        }
        boolean canEdit = canEditSpace(cm);
        if (addChatButton != null) addChatButton.setVisibility(canEdit ? View.VISIBLE : View.GONE);
        if (shareSpaceButton != null) shareSpaceButton.setVisibility(canEdit ? View.VISIBLE : View.GONE);
        if (settingsButton != null) settingsButton.setVisibility(View.VISIBLE);

        chats.clear();
        List<String> allSpacePeers = new ArrayList<>(cm.peers);
        for (String peer : cm.localPeers) if (!allSpacePeers.contains(peer)) allSpacePeers.add(peer);
        for (Conversation c : ChatStore.conversations()) {
            if (allSpacePeers.contains(c.peer)) chats.add(c);
        }
        // Keep a place for chats that have no conversation row yet.
        for (String peer : allSpacePeers) {
            boolean known = false;
            for (Conversation c : chats) if (peer.equals(c.peer)) { known = true; break; }
            if (!known) {
                Conversation c = new Conversation(peer, ChatStore.titleFor(peer), "", 0L, false, false);
                chats.add(c);
            }
        }
        ensureMemberCounts();
        adapter.notifyDataSetChanged();
        if (empty != null) empty.setVisibility(chats.isEmpty() ? View.VISIBLE : View.GONE);
        syncSharedIfOwner(cm);
    }

    /** Counts channel/group audiences off the UI thread, then redraws rows. */
    private void ensureMemberCounts() {
        if (memberCountsFetching) return;
        final List<String> missing = new ArrayList<>();
        for (Conversation c : chats) {
            if (c == null || c.peer == null) continue;
            if (c.type != com.haligali.messenger.model.ChatType.CHANNEL
                    && c.type != com.haligali.messenger.model.ChatType.GROUP) continue;
            if (!memberCounts.containsKey(c.peer)) missing.add(c.peer);
        }
        if (missing.isEmpty()) return;
        memberCountsFetching = true;
        new Thread(() -> {
            for (String peer : missing) {
                int n = CommunityUi.audienceCount(getApplicationContext(), peer);
                memberCounts.put(peer, n);
            }
            memberCountsFetching = false;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) adapter.notifyDataSetChanged();
            });
        }, "space-member-counts").start();
    }

    private final class ChatAdapter extends BaseAdapter {
        @Override public int getCount() { return chats.size(); }
        @Override public Object getItem(int position) { return chats.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) row = LayoutInflater.from(CommunityActivity.this)
                    .inflate(R.layout.item_chat, parent, false);
            Conversation c = chats.get(position);
            return CommunityUi.bindChatRow(row, c, memberCounts.getOrDefault(c.peer, 0));
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
