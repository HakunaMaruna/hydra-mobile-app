package com.haligali.messenger.ui;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.EditText;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.CommunityStore;
import com.haligali.messenger.util.Permissions;
import com.haligali.messenger.util.SpacePrefs;

import java.util.ArrayList;
import java.util.List;

/** One space: its chats, drawn exactly like the chats tab, plus add/remove. */
public class CommunityActivity extends BaseActivity {

    private static final String EXTRA_ID = "communityId";

    private String communityId;
    private ListView list;
    private TextView empty;
    private TextView title;
    private TextView description;
    private TextView pinnedPostView;
    private ImageButton addChatButton;
    private ImageButton shareSpaceButton;
    private ImageButton settingsButton;
    private ChatAdapter adapter;
    private final List<Conversation> chats = new ArrayList<>();
    /** List rows: Conversation for a chat, String for a category header. */
    private final List<Object> rows = new ArrayList<>();
    private ImageView headerPhoto;
    private TextView headerLetter;
    private TextView headerStats;
    private View pinnedCard;
    /** Audience sizes for channel/group rows, like in the chats tab. */
    private final java.util.Map<String, Integer> memberCounts = new java.util.HashMap<>();
    private volatile boolean memberCountsFetching;
    private volatile boolean sharedSyncing;
    private volatile boolean photoSyncing;
    private String bridgeRoomsSignature = "";
    private ActivityResultLauncher<String> spacePhotoPicker;
    private ActivityResultLauncher<android.content.Intent> spacePhotoCrop;
    private Uri pendingSettingsPhoto;
    private ImageView settingsPhotoView;
    private TextView settingsPhotoLetterView;

    @NonNull public static Intent intent(@NonNull Context ctx, @NonNull String communityId) {
        Intent i = new Intent(ctx, CommunityActivity.class);
        i.putExtra(EXTRA_ID, communityId);
        return i;
    }

    private void applyPickedSpacePhoto(android.net.Uri uri) {
        pendingSettingsPhoto = uri;
        if (settingsPhotoView != null) {
            settingsPhotoView.setColorFilter(null);
            settingsPhotoView.setPadding(0, 0, 0, 0);
            byte[] raw = readPickedBytes(uri);
            if (raw != null && com.haligali.messenger.util.AvatarStore.isGifBytes(raw)) {
                try { settingsPhotoView.setImageDrawable(new com.haligali.messenger.util.GifDrawable(raw)); }
                catch (Throwable t) { settingsPhotoView.setImageURI(uri); }
            } else {
                settingsPhotoView.setImageURI(uri);
            }
            settingsPhotoView.setVisibility(View.VISIBLE);
        }
        if (settingsPhotoLetterView != null) settingsPhotoLetterView.setVisibility(View.GONE);
    }

    private byte[] readPickedBytes(android.net.Uri uri) {
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 20 * 1024 * 1024) return null;
            }
            return bos.toByteArray();
        } catch (Throwable t) { return null; }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_community);

        communityId = getIntent().getStringExtra(EXTRA_ID);
        if (communityId == null) { finish(); return; }

        spacePhotoCrop = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
            if (res.getResultCode() != RESULT_OK || res.getData() == null) return;
            String path = res.getData().getStringExtra(AvatarCropActivity.EXTRA_OUT_PATH);
            if (path != null && !path.isEmpty()) applyPickedSpacePhoto(android.net.Uri.fromFile(new java.io.File(path)));
        });
        spacePhotoPicker = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (uri == null) return;
            byte[] raw = readPickedBytes(uri);
            if (raw != null && com.haligali.messenger.util.AvatarStore.isGifBytes(raw)) {
                applyPickedSpacePhoto(uri);
                return;
            }
            String p = uri.getPath();
            if (p == null || !p.contains("/avatar_crop/")) {
                try {
                    android.content.Intent crop = new android.content.Intent(this, AvatarCropActivity.class);
                    crop.putExtra(AvatarCropActivity.EXTRA_URI, uri.toString());
                    spacePhotoCrop.launch(crop);
                    return;
                } catch (Exception ignored) {}
            }
            applyPickedSpacePhoto(uri);
        });

        findViewById(R.id.back).setOnClickListener(v -> finish());
        title = findViewById(R.id.communityTitle);
        description = findViewById(R.id.communityDescription);
        pinnedPostView = findViewById(R.id.communityPinnedPost);
        pinnedCard = findViewById(R.id.spacePinnedCard);
        headerPhoto = findViewById(R.id.spaceHeaderPhoto);
        headerLetter = findViewById(R.id.spaceHeaderLetter);
        headerStats = findViewById(R.id.spaceHeaderStats);
        View headerAvatar = findViewById(R.id.spaceHeaderAvatar);
        if (headerAvatar != null) headerAvatar.setOnClickListener(v -> {
            CommunityStore.Community current = CommunityStore.get(this, communityId);
            if (!canEditSpace(current)) return;
            try { spacePhotoPicker.launch("image/*"); } catch (Exception e) { com.haligali.messenger.util.DiagLog.w("SPACE", "photo picker failed: " + e); }
        });
        list = findViewById(R.id.communityChats);
        empty = findViewById(R.id.communityEmpty);

        shareSpaceButton = findViewById(R.id.shareSpace);
        if (shareSpaceButton != null) shareSpaceButton.setOnClickListener(v -> showShareDialog());
        settingsButton = findViewById(R.id.spaceSettings);
        if (settingsButton != null) settingsButton.setOnClickListener(v -> showSettingsDialog());
        addChatButton = findViewById(R.id.addChat);
        if (addChatButton != null) addChatButton.setOnClickListener(v ->
                startActivity(CommunityAddChatsActivity.intent(this, communityId)));
        ImageButton searchSpace = findViewById(R.id.searchSpace);
        if (searchSpace != null) searchSpace.setOnClickListener(v -> showSpaceSearchDialog());

        adapter = new ChatAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return;
            Object rowItem = rows.get(position);
            if (!(rowItem instanceof Conversation)) return;
            Conversation c = (Conversation) rowItem;
            Intent open = new Intent(this, ChatKitChatActivity.class);
            open.putExtra(ChatKitChatActivity.EXTRA_PEER, c.peer);
            open.putExtra(ChatKitChatActivity.EXTRA_TITLE,
                    c.title == null || c.title.isEmpty() ? c.peer : c.title);
            startActivity(open);
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return true;
            Object rowItem = rows.get(position);
            if (!(rowItem instanceof Conversation)) return true;
            CommunityStore.Community current = CommunityStore.get(this, communityId);
            if (!canEditSpace(current)) return true;
            Conversation c = (Conversation) rowItem;
            java.util.List<String> actions = new java.util.ArrayList<>();
            actions.add(getString(R.string.community_remove));
            actions.add(getString(R.string.community_set_category));
            com.haligali.messenger.ui.modal.ModalUi.showListPicker(this, list,
                    spacePeerLabel(c.peer), actions, which -> {
                        if (which == 0) {
                            CommunityStore.removePeer(this, communityId, c.peer);
                            Toast.makeText(this, R.string.community_remove, Toast.LENGTH_SHORT).show();
                            refresh();
                        } else if (which == 1) {
                            CommunityStore.Community cur = CommunityStore.get(this, communityId);
                            java.util.Set<String> cats = new java.util.TreeSet<>();
                            if (cur != null) for (String v : cur.peerCategories.values())
                                if (v != null && !v.trim().isEmpty()) cats.add(v.trim());
                            java.util.List<String> options = new java.util.ArrayList<>(cats);
                            options.add(getString(R.string.community_category_new));
                            options.add(getString(R.string.community_category_none));
                            com.haligali.messenger.ui.modal.ModalUi.showListPicker(this, list,
                                    getString(R.string.community_set_category), options, idx -> {
                                        if (idx < 0) return;
                                        if (idx == options.size() - 2) {
                                            final android.widget.EditText input = new android.widget.EditText(this);
                                            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                                                    .setTitle(R.string.community_category_new)
                                                    .setView(input)
                                                    .setNegativeButton(android.R.string.cancel, null)
                                                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                                                        String val = input.getText() == null ? "" : input.getText().toString().trim();
                                                        CommunityStore.setPeerCategory(this, communityId, c.peer, val);
                                                        refresh();
                                                    }).show();
                                        } else if (idx == options.size() - 1) {
                                            CommunityStore.setPeerCategory(this, communityId, c.peer, "");
                                            refresh();
                                        } else {
                                            CommunityStore.setPeerCategory(this, communityId, c.peer, options.get(idx));
                                            refresh();
                                        }
                                    });
                        }
                    });
            return true;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm != null && !photoSyncing && cm.photoUpdatedAt > 0
                && cm.photoSyncedAt != cm.photoUpdatedAt) {
            photoSyncing = true;
            final CommunityStore.Community snapshot = cm;
            new Thread(() -> {
                boolean changed;
                try {
                    changed = com.haligali.messenger.util.SpaceCloudSync.syncPhoto(
                            getApplicationContext(), snapshot);
                } catch (Throwable ignored) {
                    changed = false;
                } finally {
                    photoSyncing = false;
                }
                if (changed) {
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) refresh();
                    });
                }
            }, "space-photo-sync").start();
        }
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
        // Only the creator (owner) may change space settings.
        return cm.owner != null && me != null && cm.owner.equalsIgnoreCase(me);
    }

    private String spaceRole(CommunityStore.Community cm) {
        return CommunityStore.roleOf(cm, XmppManager.get(this).ownBareJid());
    }

    private boolean canInviteToSpace(CommunityStore.Community cm) {
        return canEditSpace(cm) || Permissions.canInvite(spaceRole(cm));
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
        if (cm == null || !canInviteToSpace(cm)) return;
        if (!canEditSpace(cm)) {
            if ("private".equals(cm.visibility)) {
                showInvitesDialog();
            } else {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT,
                        com.haligali.messenger.util.SpaceCloudSync.webLink(cm.slug, null));
                startActivity(Intent.createChooser(send, getString(R.string.community_share_title)));
            }
            return;
        }
        View content = getLayoutInflater().inflate(R.layout.dialog_community_share, null, false);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content).create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setGravity(android.view.Gravity.BOTTOM);
            dialog.getWindow().setDimAmount(0.5f);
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
    }

    private void showSettingsDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        View content = getLayoutInflater().inflate(R.layout.dialog_community_settings, null, false);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content).create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setGravity(android.view.Gravity.BOTTOM);
            dialog.getWindow().setDimAmount(0.5f);
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(
                content.findViewById(R.id.communitySettingsHeader), dialog::dismiss);
        android.widget.EditText name = content.findViewById(R.id.communitySettingsName);
        android.widget.EditText desc = content.findViewById(R.id.communitySettingsDescription);
        android.widget.EditText pinnedPost = content.findViewById(R.id.communitySettingsPinnedPost);
        View photoRow = content.findViewById(R.id.communitySettingsPhotoRow);
        settingsPhotoView = content.findViewById(R.id.communitySettingsPhoto);
        settingsPhotoLetterView = content.findViewById(R.id.communitySettingsPhotoLetter);
        TextView orderRow = content.findViewById(R.id.communitySettingsOrder);
        TextView pinRow = content.findViewById(R.id.communitySettingsPin);
        TextView muteRow = content.findViewById(R.id.communitySettingsMute);
        android.widget.CheckBox listedBox = content.findViewById(R.id.communitySettingsListed);
        TextView bannedRow = content.findViewById(R.id.communitySettingsBanned);
        TextView eventsRow = content.findViewById(R.id.communitySettingsEvents);
        pendingSettingsPhoto = null;
        if (settingsPhotoLetterView != null) {
            settingsPhotoLetterView.setText(CommunityUi.monogram(cm.name));
        }
        if (settingsPhotoView != null && cm.photo != null && !cm.photo.isEmpty()) {
            android.graphics.Bitmap bmp = CommunityUi.loadPhoto(this, cm.photo);
            if (bmp != null) {
                if (!CommunityUi.applyPhoto(settingsPhotoView, this, cm.photo)) {
                    settingsPhotoView.setImageBitmap(bmp);
                }
                settingsPhotoView.setVisibility(View.VISIBLE);
                if (settingsPhotoLetterView != null) settingsPhotoLetterView.setVisibility(View.GONE);
            }
        } else if (settingsPhotoView != null && CommunityUi.isBridgeSpace(cm)) {
            int pad = Math.round(11 * getResources().getDisplayMetrics().density);
            settingsPhotoView.setImageResource(R.drawable.ic_bridge);
            settingsPhotoView.setColorFilter(androidx.core.content.ContextCompat.getColor(this, R.color.hg_primary_text));
            settingsPhotoView.setPadding(pad, pad, pad, pad);
            settingsPhotoView.setVisibility(View.VISIBLE);
            if (settingsPhotoLetterView != null) settingsPhotoLetterView.setVisibility(View.GONE);
        }
        android.widget.RadioGroup joinMode = content.findViewById(R.id.communitySettingsJoinMode);
        android.widget.RadioButton joinOpen = content.findViewById(R.id.communitySettingsJoinOpen);
        android.widget.RadioButton joinApproval = content.findViewById(R.id.communitySettingsJoinApproval);
        TextView members = content.findViewById(R.id.communitySettingsMembers);
        TextView requests = content.findViewById(R.id.communitySettingsRequests);
        TextView invites = content.findViewById(R.id.communitySettingsInvites);
        TextView save = content.findViewById(R.id.communitySettingsSave);
        TextView share = content.findViewById(R.id.communitySettingsShare);
        TextView remove = content.findViewById(R.id.communitySettingsRemove);
        name.setText(cm.name);
        desc.setText(cm.description == null ? "" : cm.description);
        if (pinnedPost != null) pinnedPost.setText(cm.pinnedPost == null ? "" : cm.pinnedPost);
        members.setText(getString(R.string.community_members_title_n, cm.members.size()));
        boolean owner = isOwner(cm);
        boolean canEdit = canEditSpace(cm);
        boolean shared = cm.slug != null && !cm.slug.isEmpty();
        boolean canInvite = canInviteToSpace(cm);
        boolean canBan = Permissions.canBan(spaceRole(cm));
        name.setEnabled(canEdit);
        desc.setEnabled(canEdit);
        if (pinnedPost != null) pinnedPost.setEnabled(canEdit);
        joinOpen.setEnabled(canEdit);
        joinApproval.setEnabled(canEdit);
        if ("approval".equals(cm.joinMode)) joinApproval.setChecked(true);
        else joinOpen.setChecked(true);
        save.setVisibility(canEdit ? View.VISIBLE : View.GONE);
        share.setVisibility(canInvite ? View.VISIBLE : View.GONE);
        View qr = content.findViewById(R.id.communitySettingsQr);
        if (qr != null) qr.setVisibility(canInvite && shared ? View.VISIBLE : View.GONE);
        View inviteNick = content.findViewById(R.id.communitySettingsInviteNick);
        if (inviteNick != null) inviteNick.setVisibility(canInvite && shared ? View.VISIBLE : View.GONE);
        remove.setText(owner ? R.string.community_delete : R.string.community_leave);
        if (photoRow != null) photoRow.setOnClickListener(v -> {
            if (!canEdit) {
                Toast.makeText(this, R.string.community_photo_forbidden, Toast.LENGTH_SHORT).show();
                return;
            }
            try { spacePhotoPicker.launch("image/*"); } catch (Throwable ignored) {}
        });
        final String[] pinText = new String[]{getString(SpacePrefs.isPinned(this, cm.id)
                ? R.string.community_unpin_space : R.string.community_pin_space)};
        pinRow.setText(pinText[0]);
        pinRow.setOnClickListener(v -> {
            boolean now = SpacePrefs.togglePinned(this, cm.id);
            pinText[0] = getString(now ? R.string.community_unpin_space
                    : R.string.community_pin_space);
            pinRow.setText(pinText[0]);
            Toast.makeText(this, now ? R.string.community_space_pinned
                    : R.string.community_space_unpinned, Toast.LENGTH_SHORT).show();
        });
        final String[] muteText = new String[]{getString(SpacePrefs.isMuted(this, cm.id)
                ? R.string.community_unmute_space : R.string.community_mute_space)};
        muteRow.setText(muteText[0]);
        muteRow.setOnClickListener(v -> {
            boolean now = SpacePrefs.toggleMuted(this, cm.id);
            muteText[0] = getString(now ? R.string.community_unmute_space
                    : R.string.community_mute_space);
            muteRow.setText(muteText[0]);
            Toast.makeText(this, now ? R.string.community_space_muted
                    : R.string.community_space_unmuted, Toast.LENGTH_SHORT).show();
        });
        orderRow.setOnClickListener(v -> {
            dialog.dismiss();
            showOrderDialog();
        });
        if (bannedRow != null) bannedRow.setOnClickListener(v -> {
            dialog.dismiss();
            showBannedDialog();
        });
        if (eventsRow != null) eventsRow.setOnClickListener(v -> {
            dialog.dismiss();
            showEventsDialog();
        });
        if (listedBox != null) {
            boolean publicSpace = shared && "public".equals(cm.visibility);
            listedBox.setVisibility(canEdit && publicSpace ? View.VISIBLE : View.GONE);
            listedBox.setChecked(cm.listed);
            listedBox.setEnabled(canEdit);
        }
        if (bannedRow != null) {
            if (canBan && shared && !cm.banned.isEmpty()) {
                bannedRow.setText(getString(R.string.community_banned_title_n, cm.banned.size()));
                bannedRow.setVisibility(View.VISIBLE);
            } else {
                bannedRow.setVisibility(View.GONE);
            }
        }
        if (eventsRow != null) {
            if (canInvite && shared) {
                eventsRow.setText(getString(R.string.community_events_n, cm.events.size()));
                eventsRow.setVisibility(View.VISIBLE);
            } else {
                eventsRow.setVisibility(View.GONE);
            }
        }
        requests.setVisibility(View.GONE);
        invites.setVisibility(View.GONE);
        if (canInvite && shared && !cm.joinRequests.isEmpty()) {
            requests.setText(getString(R.string.community_join_requests_n, cm.joinRequests.size()));
            requests.setVisibility(View.VISIBLE);
        }
        if (canInvite && shared && "private".equals(cm.visibility)) {
            int active = 0;
            for (CommunityStore.SpaceInvite invite : cm.invites) if (invite.active) active++;
            invites.setText(getString(R.string.community_invites_n, active));
            invites.setVisibility(View.VISIBLE);
        }
        members.setOnClickListener(v -> {
            dialog.dismiss();
            startActivity(CommunityMembersActivity.intent(this, communityId));
        });
        requests.setOnClickListener(v -> {
            dialog.dismiss();
            startActivity(CommunityRequestsActivity.intent(this, communityId));
        });
        invites.setOnClickListener(v -> {
            dialog.dismiss();
            showInvitesDialog();
        });
        save.setOnClickListener(v -> {
            if (!canEditSpace(CommunityStore.get(this, communityId))) return;
            String value = name.getText() == null ? "" : name.getText().toString().trim();
            if (value.isEmpty()) {
                name.setError(getString(R.string.community_name_hint));
                return;
            }
            String descriptionValue = desc.getText() == null ? "" : desc.getText().toString().trim();
            String joinModeValue = joinApproval.isChecked() ? "approval" : "open";
            final boolean listedValue = listedBox != null && listedBox.isChecked();
            final boolean publicSpace = "public".equals(cm.visibility);
            final boolean photoChanged = pendingSettingsPhoto != null;
            if (photoChanged) {
                String savedPath = CommunityUi.savePhoto(this, communityId, pendingSettingsPhoto);
                if (savedPath != null) CommunityStore.setPhoto(this, communityId, savedPath);
                pendingSettingsPhoto = null;
            }
            CommunityStore.rename(this, communityId, value);
            CommunityStore.setDescription(this, communityId, descriptionValue);
            String pinnedPostValue = pinnedPost == null ? "" : pinnedPost.getText().toString().trim();
            CommunityStore.setPinnedPost(this, communityId, pinnedPostValue);
            CommunityStore.setJoinMode(this, communityId, joinModeValue);
            if (publicSpace) CommunityStore.setListed(this, communityId, listedValue);
            final CommunityStore.Community updated = CommunityStore.get(this, communityId);
            if (updated != null && updated.slug != null && !updated.slug.isEmpty()
                    && canEditSpace(updated)) {
                sharedSyncing = true;
                new Thread(() -> {
                    try {
                        com.haligali.messenger.util.SpaceCloudSync.publish(
                                getApplicationContext(), updated, updated.slug, updated.visibility);
                        if (photoChanged && updated.photo != null) {
                            boolean uploaded = com.haligali.messenger.util.SpaceCloudSync.uploadPhoto(
                                    getApplicationContext(), updated.slug, updated.photo);
                            if (!uploaded) {
                                runOnUiThread(() -> {
                                    if (!isFinishing() && !isDestroyed()) {
                                        Toast.makeText(this, R.string.community_photo_upload_failed,
                                                Toast.LENGTH_LONG).show();
                                    }
                                });
                            }
                        }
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
        TextView qrRow = content.findViewById(R.id.communitySettingsQr);
        if (qrRow != null) qrRow.setOnClickListener(v -> {
            CommunityStore.Community c = CommunityStore.get(this, communityId);
            if (!canInviteToSpace(c)) return;
            if (c == null || c.slug == null || c.slug.isEmpty()) {
                Toast.makeText(this, R.string.community_share_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            if ("private".equals(c.visibility) && (c.inviteToken == null || c.inviteToken.isEmpty())) {
                showInvitesDialog();
                return;
            }
            String link = com.haligali.messenger.util.SpaceCloudSync.webLink(c.slug,
                    "private".equals(c.visibility) ? c.inviteToken : null);
            com.haligali.messenger.util.QrUtil.show(this, c.name, link);
        });
        TextView inviteNickRow = content.findViewById(R.id.communitySettingsInviteNick);
        if (inviteNickRow != null) inviteNickRow.setOnClickListener(v -> {
            CommunityStore.Community c = CommunityStore.get(this, communityId);
            if (!canInviteToSpace(c)) return;
            if (c == null || c.slug == null || c.slug.isEmpty()) {
                Toast.makeText(this, R.string.community_share_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            if ("private".equals(c.visibility) && (c.inviteToken == null || c.inviteToken.isEmpty())) {
                showInvitesDialog();
                return;
            }
            final android.widget.EditText input = new android.widget.EditText(this);
            input.setHint(R.string.community_invite_nick_hint);
            input.setSingleLine(true);
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.community_invite_by_nick)
                    .setView(input)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.community_save, (d, w) -> {
                        String nick = input.getText() == null ? "" : input.getText().toString().trim();
                        if (nick.isEmpty()) return;
                        String link = com.haligali.messenger.util.SpaceCloudSync.webLink(c.slug,
                                "private".equals(c.visibility) ? c.inviteToken : null);
                        new Thread(() -> {
                            boolean ok = false;
                            try { ok = com.haligali.messenger.XmppManager.get(this).sendMessage(nick, link); }
                            catch (Throwable ignored) {}
                            final boolean sent = ok;
                            runOnUiThread(() -> {
                                if (sent) Toast.makeText(this, R.string.community_invite_sent,
                                        Toast.LENGTH_SHORT).show();
                                else {
                                    android.content.ClipboardManager cb = (android.content.ClipboardManager)
                                            getSystemService(Context.CLIPBOARD_SERVICE);
                                    if (cb != null) cb.setPrimaryClip(
                                            android.content.ClipData.newPlainText("Hydra space", link));
                                    Toast.makeText(this, R.string.community_invite_copied,
                                            Toast.LENGTH_SHORT).show();
                                }
                            });
                        }, "space-invite-nick").start();
                    })
                    .show();
        });
        TextView mediaRow = content.findViewById(R.id.communitySettingsMedia);
        if (mediaRow != null) mediaRow.setOnClickListener(v -> {
            CommunityStore.Community c = CommunityStore.get(this, communityId);
            if (c == null) return;
            java.util.List<String> items = new java.util.ArrayList<>();
            for (String peer : CommunityStore.orderedPeers(c)) {
                try {
                    for (com.haligali.messenger.model.Msg m : com.haligali.messenger.data.ChatStore.messagesFor(peer)) {
                        if (m == null || m.deletedForAll) continue;
                        if (m.mediaKind != null || m.mediaUrl != null || m.mediaLocalPath != null || m.imageUri != null) {
                            String displayName = m.fileName == null || m.fileName.isEmpty()
                                    ? (m.mediaKind == null ? "media" : m.mediaKind) : m.fileName;
                            items.add(spacePeerLabel(peer) + " · " + displayName);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (items.isEmpty()) {
                Toast.makeText(this, R.string.community_media_empty, Toast.LENGTH_SHORT).show();
                return;
            }
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.community_media_gallery)
                    .setItems(items.toArray(new String[0]), (d, w) -> {})
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        });
        TextView statsRow = content.findViewById(R.id.communitySettingsStats);
        if (statsRow != null) statsRow.setOnClickListener(v -> {
            CommunityStore.Community c = CommunityStore.get(this, communityId);
            if (c == null) return;
            long now = System.currentTimeMillis();
            long week = now - 7L * 24 * 60 * 60 * 1000;
            long month = now - 30L * 24 * 60 * 60 * 1000;
            int chats = CommunityStore.orderedPeers(c).size();
            int memberCount = c.members == null ? 0 : c.members.size();
            int msgWeek = 0, msgMonth = 0;
            java.util.Map<String, Integer> counts = new java.util.TreeMap<>();
            for (String peer : CommunityStore.orderedPeers(c)) {
                int n = 0;
                try {
                    for (com.haligali.messenger.model.Msg m : com.haligali.messenger.data.ChatStore.messagesFor(peer)) {
                        if (m == null || m.deletedForAll) continue;
                        if (m.timestamp >= week) msgWeek++;
                        if (m.timestamp >= month) msgMonth++;
                        n++;
                    }
                } catch (Throwable ignored) {}
                counts.put(spacePeerLabel(peer), n);
            }
            StringBuilder sb = new StringBuilder();
            sb.append(getString(R.string.community_stats_members, memberCount)).append("\n");
            sb.append(getString(R.string.community_stats_chats, chats)).append("\n");
            sb.append(getString(R.string.community_stats_week, msgWeek)).append("\n");
            sb.append(getString(R.string.community_stats_month, msgMonth)).append("\n\n");
            sb.append(getString(R.string.community_stats_top)).append("\n");
            java.util.List<java.util.Map.Entry<String, Integer>> top = new java.util.ArrayList<>(counts.entrySet());
            top.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            int shown = 0;
            for (java.util.Map.Entry<String, Integer> e : top) {
                if (shown >= 5) break;
                sb.append(e.getKey()).append(" — ").append(e.getValue()).append("\n");
                shown++;
            }
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle(R.string.community_stats)
                    .setMessage(sb.toString().trim())
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        });
        remove.setOnClickListener(v -> {
            dialog.dismiss();
            confirmDeleteOrLeave(cm);
        });
        if (dialog.getWindow() != null) {
            int dp = (int) (340 * getResources().getDisplayMetrics().density);
            int max = getResources().getDisplayMetrics().widthPixels - (int) (32 * getResources().getDisplayMetrics().density);
            dialog.getWindow().setLayout(Math.min(dp, max), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void showSpaceSearchDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        final java.util.List<String> ordered = CommunityStore.orderedPeers(cm);
        View root = getLayoutInflater().inflate(R.layout.dialog_list_menu, null, false);
        final android.widget.PopupWindow popup = new android.widget.PopupWindow(root, dp(320),
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(12));
        final TextView title = root.findViewById(R.id.menuTitle);
        if (title != null) title.setText(R.string.search_in_space);
        android.widget.LinearLayout items = root.findViewById(R.id.menuItems);
        if (items == null) return;
        final android.widget.EditText field = new android.widget.EditText(this);
        field.setHint(R.string.search_in_chat_hint);
        field.setSingleLine(true);
        field.setTextSize(15f);
        field.setBackgroundResource(R.drawable.bg_input);
        field.setPadding(dp(12), dp(10), dp(12), dp(10));
        items.addView(field, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        final android.widget.LinearLayout results = new android.widget.LinearLayout(this);
        results.setOrientation(android.widget.LinearLayout.VERTICAL);
        results.setPadding(0, dp(6), 0, 0);
        items.addView(results);
        final Runnable render = () -> {
            results.removeAllViews();
            String q = field.getText() == null ? "" : field.getText().toString().trim().toLowerCase(java.util.Locale.getDefault());
            int shown = 0;
            for (String peer : ordered) {
                String label = spacePeerLabel(peer);
                if (!q.isEmpty() && !(label != null && label.toLowerCase(java.util.Locale.getDefault()).contains(q))) continue;
                final String p = peer;
                shown++;
                TextView row = new TextView(this);
                String resolvedLabel = (label == null || label.isEmpty()) ? spacePeerLabel(peer) : label;
                row.setText(resolvedLabel);
                row.setTextSize(14f);
                row.setPadding(dp(12), dp(10), dp(12), dp(10));
                row.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
                row.setClickable(true);
                row.setFocusable(true);
                row.setOnClickListener(v -> {
                    popup.dismiss();
                    Intent open = new Intent(this, ChatKitChatActivity.class);
                    open.putExtra(ChatKitChatActivity.EXTRA_PEER, p);
                    open.putExtra(ChatKitChatActivity.EXTRA_TITLE,
                            (label == null || label.isEmpty()) ? spacePeerLabel(p) : label);
                    startActivity(open);
                });
                results.addView(row);
            }
            if (shown == 0) {
                TextView none = new TextView(this);
                none.setText(R.string.search_no_results);
                none.setTextSize(14f);
                none.setPadding(dp(12), dp(10), dp(12), dp(10));
                none.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
                results.addView(none);
            }
        };
        field.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { render.run(); }
        });
        render.run();
        popup.showAtLocation(list != null ? list : root,
                android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL, 0, dp(80));
        field.requestFocus();
    }

    private String spacePeerLabel(String peer) {
        try {
            for (Conversation c : ChatStore.conversations()) {
                if (peer.equals(c.peer)) {
                    String title = c.title == null ? "" : c.title.trim();
                    if (!title.isEmpty()) return title;
                }
            }
        } catch (Throwable ignored) {}
        String name = XmppManager.displayName(peer);
        return name == null || name.isEmpty() ? peer : name;
    }

    private void showOrderDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        final java.util.List<String> ordered = CommunityStore.orderedPeers(cm);
        if (ordered.isEmpty()) {
            Toast.makeText(this, R.string.community_order_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[ordered.size()];
        for (int i = 0; i < ordered.size(); i++) {
            labels[i] = (i + 1) + ". " + spacePeerLabel(ordered.get(i));
        }
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.community_order_title)
                .setItems(labels, (d, which) -> {
                    final String peer = ordered.get(which);
                    String[] actions = new String[]{
                            getString(R.string.community_order_move_up),
                            getString(R.string.community_order_move_down)
                    };
                    com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                            .setTitle(spacePeerLabel(peer))
                            .setItems(actions, (dd, action) -> {
                                boolean moved = CommunityStore.movePeer(this, communityId, peer,
                                        action == 0 ? -1 : 1);
                                if (moved) {
                                    refresh();
                                    showOrderDialog();
                                }
                            })
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String memberLabel(String jid) {
        String name = XmppManager.displayName(jid);
        return name == null || name.isEmpty() ? (jid == null ? "" : jid) : name;
    }

    private void showBannedDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null || !Permissions.canBan(spaceRole(cm))) return;
        final java.util.List<String> banned = new java.util.ArrayList<>(cm.banned);
        if (banned.isEmpty()) return;
        final String[] labels = new String[banned.size()];
        for (int i = 0; i < banned.size(); i++) labels[i] = memberLabel(banned.get(i));
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(getString(R.string.community_banned_title_n, banned.size()))
                .setItems(labels, (d, which) -> {
                    final String target = banned.get(which);
                    com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                            .setTitle(R.string.community_unban_member)
                            .setMessage(getString(R.string.community_unban_confirm, cm.name,
                                    memberLabel(target)))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(R.string.community_unban_member,
                                    (dd, w) -> memberAction("space-unban", target, null, "unban"))
                            .show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String spaceEventText(CommunityStore.SpaceEvent ev) {
        String type = ev.type == null ? "" : ev.type;
        if ("created".equals(type)) return getString(R.string.community_event_created);
        if ("settings".equals(type)) return getString(R.string.community_event_settings, ev.detail);
        if ("photo".equals(type)) return getString(R.string.community_event_photo);
        if ("joined".equals(type)) return getString(R.string.community_event_joined);
        if ("left".equals(type)) return getString(R.string.community_event_left);
        if ("requested".equals(type)) return getString(R.string.community_event_requested);
        if ("request_approved".equals(type)) return getString(R.string.community_event_request_approved);
        if ("request_rejected".equals(type)) return getString(R.string.community_event_request_rejected);
        if ("invite_created".equals(type)) return getString(R.string.community_event_invite_created);
        if ("invite_revoked".equals(type)) return getString(R.string.community_event_invite_revoked);
        if ("invite_rotated".equals(type)) return getString(R.string.community_event_invite_rotated);
        if ("role".equals(type)) return getString(R.string.community_event_role, ev.detail);
        if ("member_removed".equals(type)) return getString(R.string.community_event_member_removed);
        if ("transferred".equals(type)) return getString(R.string.community_event_transferred);
        if ("banned".equals(type)) return getString(R.string.community_event_banned);
        if ("unbanned".equals(type)) return getString(R.string.community_event_unbanned);
        return getString(R.string.community_event_other, type);
    }

    private void showEventsDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null || !canInviteToSpace(cm)) return;
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(14);
        box.setPadding(pad, dp(8), pad, dp(8));
        if (cm.events.isEmpty()) {
            TextView none = new TextView(this);
            none.setText(R.string.community_events_empty);
            none.setTextSize(14f);
            none.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
            box.addView(none);
        } else {
            java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault());
            for (int i = cm.events.size() - 1; i >= 0; i--) {
                CommunityStore.SpaceEvent ev = cm.events.get(i);
                TextView row = new TextView(this);
                String when = ev.at > 0 ? fmt.format(new java.util.Date(ev.at)) : "";
                String who = ev.actor == null || ev.actor.isEmpty() ? "" : memberLabel(ev.actor);
                String line = spaceEventText(ev);
                if (!ev.target.isEmpty() && !"role".equals(ev.type)) {
                    String targetLabel = "settings".equals(ev.type) ? ev.target : memberLabel(ev.target);
                    if (!targetLabel.isEmpty()) line = line + " · " + targetLabel;
                }
                if (!who.isEmpty()) line = who + ": " + line;
                if (!when.isEmpty()) line = when + "  " + line;
                row.setText(line);
                row.setTextSize(14f);
                row.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
                row.setPadding(0, dp(8), 0, dp(8));
                box.addView(row);
            }
        }
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(box);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(getString(R.string.community_events_n, cm.events.size()))
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showRequestsDialog() {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null || !canInviteToSpace(cm) || cm.joinRequests.isEmpty()) return;
        final java.util.List<String> pending = new java.util.ArrayList<>(cm.joinRequests);
        String[] labels = new String[pending.size()];
        for (int i = 0; i < pending.size(); i++) {
            String local = XmppManager.displayName(pending.get(i));
            labels[i] = local == null || local.isEmpty() ? pending.get(i) : local;
        }
        final String slug = cm.slug;
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(getString(R.string.community_join_requests_n, pending.size()))
                .setItems(labels, (d, which) -> {
                    String target = pending.get(which);
                    String label = labels[which];
                    com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                            .setTitle(label)
                            .setItems(new String[]{getString(R.string.community_approve_request),
                                    getString(R.string.community_reject_request)}, (dd, action) -> {
                                boolean approve = action == 0;
                                new Thread(() -> {
                                    CommunityStore.Community updated = approve
                                            ? com.haligali.messenger.util.SpaceCloudSync.approveRequest(
                                                    getApplicationContext(), slug, target)
                                            : com.haligali.messenger.util.SpaceCloudSync.rejectRequest(
                                                    getApplicationContext(), slug, target);
                                    runOnUiThread(() -> {
                                        if (isFinishing() || isDestroyed()) return;
                                        if (updated == null) {
                                            Toast.makeText(this, R.string.community_request_action_failed,
                                                    Toast.LENGTH_LONG).show();
                                            return;
                                        }
                                        Toast.makeText(this, approve
                                                ? R.string.community_request_approved
                                                : R.string.community_request_rejected,
                                                Toast.LENGTH_SHORT).show();
                                        refresh();
                                        showRequestsDialog();
                                    });
                                }, approve ? "space-approve" : "space-reject").start();
                            })
                            .setNegativeButton(android.R.string.cancel, null)
                            .show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showInvitesDialog() {
        CommunityStore.Community current = CommunityStore.get(this, communityId);
        if (current == null || !canInviteToSpace(current)
                || current.slug == null || current.slug.isEmpty()) return;
        final String slug = current.slug;
        View content = getLayoutInflater().inflate(R.layout.dialog_community_invites, null, false);
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content).create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setGravity(android.view.Gravity.BOTTOM);
            dialog.getWindow().setDimAmount(0.5f);
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(
                content.findViewById(R.id.communityInvitesHeader), dialog::dismiss);
        android.widget.EditText hours = content.findViewById(R.id.communityInviteHours);
        android.widget.EditText maxUses = content.findViewById(R.id.communityInviteMaxUses);
        TextView create = content.findViewById(R.id.communityInviteCreate);
        android.widget.LinearLayout list = content.findViewById(R.id.communityInviteList);
        populateInvites(list, dialog);
        create.setOnClickListener(v -> {
            int h;
            int m;
            try {
                String hs = hours.getText() == null ? "0" : hours.getText().toString().trim();
                String ms = maxUses.getText() == null ? "0" : maxUses.getText().toString().trim();
                h = hs.isEmpty() ? 0 : Integer.parseInt(hs);
                m = ms.isEmpty() ? 0 : Integer.parseInt(ms);
            } catch (NumberFormatException e) {
                Toast.makeText(this, R.string.community_invite_action_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            if (h < 0 || h > 8760 || m < 0 || m > 10000) {
                Toast.makeText(this, R.string.community_invite_action_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            final int expiryHours = h;
            final int uses = m;
            create.setEnabled(false);
            new Thread(() -> {
                String token = com.haligali.messenger.util.SpaceCloudSync.createInvite(
                        getApplicationContext(), slug, expiryHours, uses);
                final String link = token == null ? null
                        : com.haligali.messenger.util.SpaceCloudSync.webLink(slug, token);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    create.setEnabled(true);
                    if (link == null) {
                        Toast.makeText(this, R.string.community_invite_action_failed,
                                Toast.LENGTH_LONG).show();
                        return;
                    }
                    android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                            getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("Hydra space", link));
                    hours.setText("0");
                    maxUses.setText("0");
                    Toast.makeText(this, R.string.community_invite_created,
                            Toast.LENGTH_SHORT).show();
                    populateInvites(list, dialog);
                    refresh();
                });
            }, "space-invite-create").start();
        });
    }

    private void populateInvites(android.widget.LinearLayout container,
                                 androidx.appcompat.app.AlertDialog parentDialog) {
        if (container == null) return;
        container.removeAllViews();
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null) return;
        if (cm.invites.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.community_invites_empty);
            empty.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
            empty.setTextSize(14f);
            empty.setPadding(0, dp(8), 0, dp(8));
            container.addView(empty);
            return;
        }
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm",
                java.util.Locale.getDefault());
        for (final CommunityStore.SpaceInvite inv : cm.invites) {
            String shortId = inv.id.length() > 6 ? inv.id.substring(0, 6) : inv.id;
            String uses = inv.maxUses > 0
                    ? getString(R.string.community_invite_uses, inv.uses, inv.maxUses)
                    : getString(R.string.community_invite_uses_unlimited, inv.uses);
            String expiry = inv.expiresAt <= 0
                    ? getString(R.string.community_invite_never)
                    : getString(R.string.community_invite_expires,
                            fmt.format(new java.util.Date(inv.expiresAt)));
            String text = "#" + shortId + " · " + uses + " · " + expiry;
            if (!inv.active) text += " · " + getString(R.string.community_invite_inactive);
            TextView row = new TextView(this);
            row.setText(text);
            row.setTextSize(14f);
            row.setPadding(0, dp(10), 0, dp(10));
            row.setTextColor(androidx.core.content.ContextCompat.getColor(this,
                    inv.active ? R.color.text_primary : R.color.text_secondary));
            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                    .setTitle("#" + shortId)
                    .setMessage(R.string.community_invite_revoke)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.community_invite_revoke, (d, w) -> {
                        CommunityStore.Community space = CommunityStore.get(this, communityId);
                        if (space == null || space.slug == null) return;
                        final String slug = space.slug;
                        new Thread(() -> {
                            CommunityStore.Community updated = com.haligali.messenger.util.SpaceCloudSync
                                    .revokeInvite(getApplicationContext(), slug, inv.id);
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                if (updated == null) {
                                    Toast.makeText(this, R.string.community_invite_action_failed,
                                            Toast.LENGTH_LONG).show();
                                    return;
                                }
                                Toast.makeText(this, R.string.community_invite_revoked,
                                        Toast.LENGTH_SHORT).show();
                                refresh();
                                if (parentDialog != null && parentDialog.isShowing()) {
                                    parentDialog.dismiss();
                                }
                                if (isFinishing() || isDestroyed()) return;
                                // Reopen invites dialog to show the updated list.
                                showInvitesDialog();
                            });
                        }, "space-invite-revoke").start();
                    })
                    .show());
            container.addView(row);
        }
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
            String roleRes;
            if (member.equalsIgnoreCase(cm.owner)) {
                roleRes = getString(R.string.community_role_owner);
            } else if (cm.admins.contains(member) || containsIgnoreCase(cm.admins, member)) {
                roleRes = getString(R.string.community_role_admin);
            } else if (containsIgnoreCase(cm == null ? null : cm.moderators, member)) {
                roleRes = getString(R.string.tag_moderator);
            } else {
                roleRes = getString(R.string.community_role_member);
            }
            android.widget.TextView row = new android.widget.TextView(this);
            row.setText((local == null || local.isEmpty() ? member : local) + " · " + roleRes);
            row.setTextSize(15f);
            row.setPadding(pad, dp(12), pad, dp(12));
            row.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
            boolean self = me != null && member.equalsIgnoreCase(me);
            boolean isTargetOwner = cm.owner != null && member.equalsIgnoreCase(cm.owner);
            String actorRole = CommunityStore.roleOf(cm, me);
            String targetRole = CommunityStore.roleOf(cm, member);
            boolean canAct = canEdit && !self && !isTargetOwner
                    && Permissions.canModerateTarget(actorRole, targetRole);
            if (canAct) {
                final String target = member;
                row.setClickable(true);
                row.setFocusable(true);
                row.setForeground(this.getResources().getDrawable(R.drawable.tab_ripple, getTheme()));
                row.setOnClickListener(v -> showMemberActions(cm, target, local));
            }
            box.addView(row);
        }
        androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(getString(R.string.community_members_title_n, members.size()))
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dialog);
    }

    private static boolean containsIgnoreCase(java.util.List<String> list, String value) {
        if (list == null || value == null) return false;
        for (String item : list) if (value.equalsIgnoreCase(item)) return true;
        return false;
    }

    private void showMemberActions(CommunityStore.Community cm, String target,
                                   String display) {
        final boolean owner = isOwner(cm);
        final String actorRole = CommunityStore.roleOf(cm, XmppManager.get(this).ownBareJid());
        final String targetRole = CommunityStore.roleOf(cm, target);
        if (!Permissions.canModerateTarget(actorRole, targetRole)) return;
        final java.util.List<Integer> actions = new java.util.ArrayList<>();
        final java.util.List<String> labels = new java.util.ArrayList<>();
        if (owner) {
            actions.add(1);
            labels.add(getString(Permissions.ADMIN.equals(targetRole)
                    ? R.string.community_revoke_admin : R.string.community_make_admin));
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
            labels.add(getString(R.string.room_member_ban));
        }
        if (labels.isEmpty()) return;
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(display == null || display.isEmpty() ? target : display)
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    int action = actions.get(which);
                    if (action == 1) {
                        String role = Permissions.ADMIN.equals(targetRole) ? "member" : "admin";
                        memberAction("space-role", target, role, null);
                    } else if (action == 5) {
                        memberAction("space-role", target,
                                Permissions.MODERATOR.equals(targetRole) ? "member" : "moderator", null);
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
                    } else if (action == 4) {
                        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                                .setTitle(R.string.room_member_ban)
                                .setMessage(getString(R.string.community_ban_confirm, cm.name,
                                        display == null || display.isEmpty() ? target : display))
                                .setNegativeButton(android.R.string.cancel, null)
                                .setPositiveButton(R.string.room_member_ban,
                                        (dd, w) -> memberAction("space-ban", target, null, "ban"))
                                .show();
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
            } else if ("ban".equals(kind)) {
                updated = com.haligali.messenger.util.SpaceCloudSync.banMember(
                        getApplicationContext(), slug, target);
            } else if ("unban".equals(kind)) {
                updated = com.haligali.messenger.util.SpaceCloudSync.unbanMember(
                        getApplicationContext(), slug, target);
            } else {
                updated = null;
            }
            final boolean ok = updated != null;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!ok) {
                    int failed = ("ban".equals(kind) || "unban".equals(kind))
                            ? R.string.community_ban_action_failed
                            : R.string.community_member_action_failed;
                    Toast.makeText(this, failed, Toast.LENGTH_LONG).show();
                    return;
                }
                if ("ban".equals(kind)) {
                    Toast.makeText(this, R.string.community_ban_done, Toast.LENGTH_SHORT).show();
                } else if ("unban".equals(kind)) {
                    Toast.makeText(this, R.string.community_unban_done, Toast.LENGTH_SHORT).show();
                }
                refresh();
                if ("unban".equals(kind)) showBannedDialog();
                else startActivity(CommunityMembersActivity.intent(this, communityId));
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
        if (headerStats != null) {
            String vis = "public".equals(cm.visibility) ? getString(R.string.space_visibility_public)
                    : "private".equals(cm.visibility) ? getString(R.string.space_visibility_private)
                    : getString(R.string.space_visibility_local);
            int memberCount = cm.members == null ? 0 : cm.members.size();
            if (memberCount == 0 && cm.owner != null) memberCount = 1;
            String stats = vis + " · " + getString(R.string.community_count, cm.peers.size())
                    + " · " + getString(R.string.community_header_members, memberCount);
            headerStats.setText(stats);
        }
        if (headerPhoto != null && headerLetter != null) {
            boolean hasPhoto = false;
            if (cm.photo != null && !cm.photo.isEmpty()) {
                android.graphics.Bitmap bmp = CommunityUi.loadPhoto(this, cm.photo);
                if (bmp != null) {
                    if (!CommunityUi.applyPhoto(headerPhoto, this, cm.photo)) {
                        headerPhoto.setImageBitmap(bmp);
                    }
                    hasPhoto = true;
                }
            }
            if (hasPhoto) {
                headerPhoto.setVisibility(View.VISIBLE);
                headerLetter.setVisibility(View.GONE);
            } else if (CommunityUi.isBridgeSpace(cm)) {
                int pad = Math.round(14 * getResources().getDisplayMetrics().density);
                headerPhoto.setImageResource(R.drawable.ic_bridge);
                headerPhoto.setColorFilter(androidx.core.content.ContextCompat.getColor(
                        this, R.color.hg_primary_text));
                headerPhoto.setPadding(pad, pad, pad, pad);
                headerPhoto.setVisibility(View.VISIBLE);
                headerLetter.setVisibility(View.GONE);
            } else {
                headerPhoto.setVisibility(View.GONE);
                headerPhoto.setColorFilter(null);
                headerPhoto.setPadding(0, 0, 0, 0);
                String letter = CommunityUi.monogram(cm.name);
                headerLetter.setText(letter);
                headerLetter.setTextSize(letter.codePointCount(0, letter.length()) >= 2 ? 16f : 22f);
                headerLetter.setVisibility(View.VISIBLE);
            }
        }
        if (pinnedPostView != null) {
            String post = cm.pinnedPost == null ? "" : cm.pinnedPost.trim();
            pinnedPostView.setText(post);
            if (pinnedCard != null) pinnedCard.setVisibility(post.isEmpty() ? View.GONE : View.VISIBLE);
            pinnedPostView.setVisibility(post.isEmpty() ? View.GONE : View.VISIBLE);
        }
        boolean canEdit = canEditSpace(cm);
        if (addChatButton != null) addChatButton.setVisibility(canEdit ? View.VISIBLE : View.GONE);
        if (shareSpaceButton != null) shareSpaceButton.setVisibility(canInviteToSpace(cm) ? View.VISIBLE : View.GONE);
        if (settingsButton != null) settingsButton.setVisibility(View.VISIBLE);

        chats.clear();
        java.util.Map<String, Conversation> known = new java.util.HashMap<>();
        for (Conversation c : ChatStore.conversations()) known.put(c.peer, c);
        for (String peer : CommunityStore.orderedPeers(cm)) {
            Conversation c = known.get(peer);
            if (c == null) {
                c = new Conversation(peer, ChatStore.titleFor(peer), "", 0L, false, false);
            }
            chats.add(c);
        }
        // Group chats by their category: plain chats first, then each category
        // as a quiet section header, keeping the chosen order inside a group.
        rows.clear();
        java.util.LinkedHashMap<String, List<Conversation>> groups = new java.util.LinkedHashMap<>();
        for (Conversation c : chats) {
            String cat = cm.peerCategories == null ? null : cm.peerCategories.get(c.peer);
            cat = cat == null ? "" : cat.trim();
            List<Conversation> bucket = groups.get(cat);
            if (bucket == null) { bucket = new ArrayList<>(); groups.put(cat, bucket); }
            bucket.add(c);
        }
        List<Conversation> plain = groups.remove("");
        if (plain != null) rows.addAll(plain);
        for (java.util.Map.Entry<String, List<Conversation>> e : groups.entrySet()) {
            rows.add(e.getKey());
            rows.addAll(e.getValue());
        }
        ensureMemberCounts();
        adapter.notifyDataSetChanged();
        if (empty != null) empty.setVisibility(chats.isEmpty() ? View.VISIBLE : View.GONE);
        syncSharedIfOwner(cm);
        prepareBridgeRooms(cm);
    }

    /** Ensure imported Telegram rooms have local threads, titles, membership and avatars. */
    private void prepareBridgeRooms(@NonNull CommunityStore.Community cm) {
        if (cm.peers == null) return;
        final List<String> bridgePeers = new ArrayList<>();
        for (String peer : cm.peers) {
            if (ChatStore.isBridgePeer(peer)) bridgePeers.add(peer);
        }
        if (bridgePeers.isEmpty()) return;
        String signature = new java.util.TreeSet<>(bridgePeers).toString();
        if (signature.equals(bridgeRoomsSignature)) return;
        bridgeRoomsSignature = signature;
        final Context app = getApplicationContext();
        new Thread(() -> {
            try {
                ChatStore.init(app);
                XmppManager xm = XmppManager.get(app);
                for (String peer : bridgePeers) xm.ensureBridgeRoom(peer);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("SPACE",
                        "bridge rooms prepare failed: " + t);
            }
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) refresh();
            });
        }, "bridge-space-rooms").start();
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
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) {
            return rows.get(position) instanceof String ? 1 : 0;
        }
        @Override public boolean isEnabled(int position) {
            return !(rows.get(position) instanceof String);
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Object item = rows.get(position);
            if (item instanceof String) {
                View header = convertView;
                if (header == null) header = LayoutInflater.from(CommunityActivity.this)
                        .inflate(R.layout.item_space_section, parent, false);
                TextView label = header.findViewById(R.id.sectionTitle);
                if (label != null) {
                    label.setText(getString(R.string.community_category_title,
                            (String) item, categoryCount((String) item)));
                }
                return header;
            }
            View row = convertView;
            if (row == null) row = LayoutInflater.from(CommunityActivity.this)
                    .inflate(R.layout.item_chat, parent, false);
            Conversation c = (Conversation) item;
            return CommunityUi.bindChatRow(row, c, memberCounts.getOrDefault(c.peer, 0));
        }
    }

    private int categoryCount(String category) {
        int n = 0;
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null || cm.peerCategories == null) return 0;
        for (Conversation c : chats) {
            String cat = cm.peerCategories.get(c.peer);
            if (cat != null && category.equals(cat.trim())) n++;
        }
        return n;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
