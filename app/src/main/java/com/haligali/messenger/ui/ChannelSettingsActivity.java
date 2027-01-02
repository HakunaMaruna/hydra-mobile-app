package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.miniapp.CatalogApi;
import com.haligali.messenger.miniapp.MiniAppRegistry;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.ChannelAddress;
import com.haligali.messenger.util.ChannelInviteLinks;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.FriendsStore;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Owner/admin screen for an XMPP MUC channel: photo, description, invitations
 * and per-channel OMEMO. The room itself enforces permissions; this screen is
 * the UI entry point and keeps a local copy of the metadata.
 */
public class ChannelSettingsActivity extends BaseActivity {
    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_INVITE = "invite";

    private String roomJid;
    private String title;
    private XmppManager xmpp;

    private ImageView avatarPhoto;
    private TextView avatarLetter;
    private EditText channelNameField;
    private android.widget.ImageButton editNameBtn;
    private android.widget.ImageButton editAddressBtn;
    private android.view.View channelSaveBar;
    private android.view.View channelSaveButton;
    private boolean nameEditing;
    private boolean savingInfo;
    private TextView channelAddressValue;
    private EditText descriptionField;
    private EditText tagsField;
    private ChipGroup chipTags;
    private EditText newTagInput;
    private SwitchCompat omemoSwitch;
    private TextView memberCount;

    // Roles / privacy / admins (channel one-way publishing).
    private TextView roleLabel;
    private LinearLayout adminList;
    private TextView addAdminButton;
    private View privacyCard;
    private SwitchCompat privateSwitch;
    private View publishedCard;
    private View adminsOnlyCard;
    private SwitchCompat publishedSwitch;
    private SwitchCompat adminsOnlySwitch;
    private TextView settingsTitle;
    private TextView membersTitle;
    private boolean isGroupRoom;
    private boolean managerRole;
    private boolean canInvite;
    private boolean roomOwner;
    private boolean bindingPublished;
    private boolean bindingAdminsOnly;
    private boolean bindingPrivate;
    // Group-only extras: slow mode, granular permissions and removed users.
    private View slowModeCard;
    private TextView slowModeValue;
    private View permissionsCard;
    private View removedUsersCard;

    // Public address (@username) and invite links with expiry / usage limit.
    private TextView channelUsername;
    private TextView channelPublicLink;
    private View inviteLinksCard;
    private LinearLayout inviteLinkList;
    /** Guards the async server refresh appended after each renderInviteLinks(). */
    private boolean inviteRefreshInFlight;

    // Stage 3: publication settings.
    private View signatureCard;
    private SwitchCompat signatureSwitch;
    private View protectedCard;
    private SwitchCompat protectedSwitch;
    private View commentsCard;
    private SwitchCompat commentsSwitch;
    private boolean bindingComments;
    private TextView autoDeleteLabel;

    // Room mini-apps (owner/admin attach catalog apps, members launch them in chat).
    private View roomAppsCard;
    private LinearLayout roomAppsList;
    private TextView addRoomAppButton;
    private final List<CatalogApi.CatalogItem> roomApps = new ArrayList<>();
    // Room widgets: only the creator (owner) may attach/remove them.
    private View roomWidgetsCard;
    private LinearLayout roomWidgetsList;
    private TextView addRoomWidgetButton;
    private final List<CatalogApi.CatalogItem> roomWidgets = new ArrayList<>();

    private final ActivityResultLauncher<String> pickPhoto =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) onPhotoPicked(uri);
            });

    private final ActivityResultLauncher<android.content.Intent> cropLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (res.getResultCode() != RESULT_OK || res.getData() == null) return;
                String path = res.getData().getStringExtra(AvatarCropActivity.EXTRA_OUT_PATH);
                if (path != null && !path.isEmpty()) savePhoto(android.net.Uri.fromFile(new java.io.File(path)));
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_channel_settings);
        ChatStore.init(this);
        xmpp = XmppManager.get(this);

        roomJid = getIntent().getStringExtra(EXTRA_JID);
        title = getIntent().getStringExtra(EXTRA_TITLE);
        if (roomJid == null) roomJid = "";
        if (title == null || title.isEmpty()) title = XmppManager.displayName(roomJid);
        title = XmppManager.cleanRoomDisplayName(title);

        findViewById(R.id.back).setOnClickListener(v -> finish());

        avatarPhoto = findViewById(R.id.avatarPhoto);
        avatarLetter = findViewById(R.id.avatar);
        // Force a true oval clip: relying on the background shape's outline
        // left square photo corners sticking out past the ring on some OEMs.
        android.view.ViewOutlineProvider ovalClip = new android.view.ViewOutlineProvider() {
            @Override public void getOutline(android.view.View view, android.graphics.Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        };
        avatarPhoto.setOutlineProvider(ovalClip);
        avatarPhoto.setClipToOutline(true);
        android.view.View changePhoto = findViewById(R.id.changePhoto);
        if (changePhoto != null) {
            changePhoto.setOutlineProvider(ovalClip);
            changePhoto.setClipToOutline(true);
        }
        descriptionField = findViewById(R.id.channelDescription);
        chipTags = findViewById(R.id.chipTags);
        newTagInput = findViewById(R.id.newTagInput);
        omemoSwitch = findViewById(R.id.omemoSwitch);
        memberCount = findViewById(R.id.memberCount);

        channelNameField = findViewById(R.id.channelName);
        if (channelNameField != null) { channelNameField.setText(title); channelNameField.setEnabled(false); }
        editNameBtn = findViewById(R.id.editNameBtn);
        channelSaveBar = findViewById(R.id.channelSaveBar);
        channelSaveButton = findViewById(R.id.channelSaveButton);
        editAddressBtn = findViewById(R.id.editAddressBtn);
        channelAddressValue = findViewById(R.id.channelAddressValue);
        if (editNameBtn != null && channelNameField != null) {
            editNameBtn.setOnClickListener(v -> {
                channelNameField.setEnabled(true);
                channelNameField.requestFocus();
                channelNameField.setSelection(channelNameField.getText() == null ? 0 : channelNameField.getText().length());
                nameEditing = true;
                editNameBtn.setVisibility(View.GONE);
            });
        }
        if (editAddressBtn != null) editAddressBtn.setOnClickListener(v -> showAddressDialog());

        findViewById(R.id.changePhoto).setVisibility(View.GONE);
        findViewById(R.id.changePhoto).setOnClickListener(v -> {
            try {
                pickPhoto.launch("image/*");
            } catch (Throwable t) {
                // No picker app installed: fail with a message, not a crash.
                DiagLog.w("CHANNEL", "photo picker launch failed: " + t);
                Toast.makeText(this, R.string.room_photo_failed, Toast.LENGTH_SHORT).show();
            }
        });
        android.view.View removePhotoView = findViewById(R.id.removePhoto);
        if (removePhotoView != null) removePhotoView.setOnClickListener(v -> removePhoto());

        descriptionField.setText(RichText.fromHtml(ChannelSettings.description(this, roomJid)));
        descriptionField.setEnabled(false);

        // Load and display tags as chips
        chipTags = findViewById(R.id.chipTags);
        newTagInput = findViewById(R.id.newTagInput);
        loadTagsAsChips();

        if (channelSaveButton != null) {
            channelSaveButton.setEnabled(false);
            channelSaveButton.setOnClickListener(v -> saveDescription());
        }
        RichTextPanel.attach(findViewById(android.R.id.content), (RichEditText) descriptionField);

        omemoSwitch.setEnabled(false);
        omemoSwitch.setChecked(ChannelSettings.encrypted(this, roomJid));
        omemoSwitch.setOnCheckedChangeListener((btn, checked) -> setEncryption(checked));

        findViewById(R.id.inviteButton).setOnClickListener(v -> openInviteScreen());
        {
            android.view.View membersRow = findViewById(R.id.membersOpenRow);
            if (membersRow != null) membersRow.setOnClickListener(v -> {
                Intent mi = new Intent(this, RoomMembersActivity.class);
                mi.putExtra(RoomMembersActivity.EXTRA_ROOM, roomJid);
                startActivity(mi);
            });
        }

        roleLabel = findViewById(R.id.channelRoleLabel);
        adminList = findViewById(R.id.adminList);
        addAdminButton = findViewById(R.id.addAdminButton);
        privacyCard = findViewById(R.id.privacyCard);
        privateSwitch = findViewById(R.id.privateSwitch);
        publishedCard = findViewById(R.id.publishedCard);
        adminsOnlyCard = findViewById(R.id.adminsOnlyCard);
        publishedSwitch = findViewById(R.id.publishedSwitch);
        adminsOnlySwitch = findViewById(R.id.adminsOnlySwitch);
        settingsTitle = findViewById(R.id.settingsTitle);
        membersTitle = findViewById(R.id.membersTitle);
        // Owner/admin cards start hidden and are revealed by applyRoleUi once
        // the affiliation is known (fail closed: unknown role is not owner).
        if (privacyCard != null) privacyCard.setVisibility(View.GONE);
        if (inviteLinksCard != null) inviteLinksCard.setVisibility(View.GONE);
        if (signatureCard != null) signatureCard.setVisibility(View.GONE);
        if (protectedCard != null) protectedCard.setVisibility(View.GONE);
        if (addAdminButton != null) addAdminButton.setVisibility(View.GONE);
        if (publishedCard != null) publishedCard.setVisibility(View.GONE);
        privateSwitch.setChecked(ChannelSettings.inviteOnly(this, roomJid));
        privateSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (bindingPrivate) return;
            applyPrivacy(checked);
        });
        addAdminButton.setOnClickListener(v -> showAddAdminDialog());
        // Group chats share this screen; relabel and show the extra toggles.
        isGroupRoom = com.haligali.messenger.data.ChatStore.typeOf(roomJid)
                == com.haligali.messenger.model.ChatType.GROUP;
        if (isGroupRoom) {
            if (settingsTitle != null) settingsTitle.setText(R.string.group_settings_title);
            if (membersTitle != null) membersTitle.setText(R.string.group_members_title);
            TextView membersSubtitle = findViewById(R.id.membersSubtitle);
            if (membersSubtitle != null) membersSubtitle.setText(R.string.channel_members_subtitle);
            TextView membersLabel = findViewById(R.id.membersSectionLabel);
            if (membersLabel != null) membersLabel.setText(R.string.room_group_members);
            TextView inviteBtn = findViewById(R.id.inviteButton);
            if (inviteBtn != null) inviteBtn.setText(R.string.group_invite_members);
            if (adminsOnlyCard != null) adminsOnlyCard.setVisibility(View.GONE);
            TextView addressLabel = findViewById(R.id.addressLabel);
            if (addressLabel != null) addressLabel.setText(R.string.group_address_label);
            TextView descriptionLabel = findViewById(R.id.descriptionLabel);
            if (descriptionLabel != null) descriptionLabel.setText(R.string.group_description_label);
            TextView tagsLabel = findViewById(R.id.tagsLabel);
            if (tagsLabel != null) tagsLabel.setText(R.string.group_tags_label);
            TextView autodeleteLabel = findViewById(R.id.autodeleteStaticLabel);
            if (autodeleteLabel != null) autodeleteLabel.setText(R.string.group_autodelete_label);
            TextView adminSection = findViewById(R.id.adminSectionTitle);
            if (adminSection != null) adminSection.setText(R.string.group_admin_section);
            TextView addressSection = findViewById(R.id.addressSectionTitle);
            if (addressSection != null) addressSection.setText(R.string.group_address_section);
            if (channelNameField != null) channelNameField.setHint(R.string.group_name_hint);
            if (descriptionField != null) descriptionField.setHint(R.string.group_description_hint);
            TextView omemoHint = findViewById(R.id.omemoHint);
            if (omemoHint != null) omemoHint.setText(R.string.group_encryption_hint);
            TextView privateTitle = findViewById(R.id.privateTitle);
            if (privateTitle != null) privateTitle.setText(R.string.group_private);
            // A stale GROUP must not label a moderated channel as a group:
            // confirm the kind with the server and reopen the screen as a channel.
            new Thread(() -> {
                com.haligali.messenger.model.ChatType confirmed;
                try { confirmed = xmpp.reconcileRoomType(roomJid); } catch (Throwable t) { return; }
                if (confirmed == com.haligali.messenger.model.ChatType.CHANNEL) {
                    runOnUiThread(() -> {
                        if (!isFinishing()) recreate();
                    });
                }
            }, "room-kind-confirm").start();
        }
        styleSwitch(privateSwitch);
        styleSwitch(omemoSwitch);
        if (publishedSwitch != null) {
            styleSwitch(publishedSwitch);
            publishedSwitch.setChecked(ChannelSettings.published(this, roomJid));
            publishedSwitch.setOnCheckedChangeListener((btn, checked) -> {
                if (bindingPublished) return;
                publishedSwitch.setEnabled(false);
                new Thread(() -> {
                    boolean ok = false;
                    try { ok = xmpp.setRoomPublished(roomJid, checked); } catch (Throwable t) { DiagLog.w("CHANNEL", "published: " + t); }
                    final boolean done = ok;
                    runOnUiThread(() -> {
                        publishedSwitch.setEnabled(true);
                        if (done) {
                            Toast.makeText(this, checked ? R.string.room_published_on : R.string.room_published_off, Toast.LENGTH_SHORT).show();
                        } else {
                            bindingPublished = true;
                            publishedSwitch.setChecked(!checked);
                            bindingPublished = false;
                            Toast.makeText(this, R.string.room_published_failed, Toast.LENGTH_SHORT).show();
                        }
                    });
                }, "room-published").start();
            });
        }
        if (adminsOnlySwitch != null) {
            styleSwitch(adminsOnlySwitch);
            adminsOnlySwitch.setChecked(ChannelSettings.adminsOnly(this, roomJid));
            adminsOnlySwitch.setOnCheckedChangeListener((btn, checked) -> {
                if (bindingAdminsOnly) return;
                adminsOnlySwitch.setEnabled(false);
                new Thread(() -> {
                    boolean ok = false;
                    try { ok = xmpp.setAdminsOnly(roomJid, checked); } catch (Throwable t) { DiagLog.w("CHANNEL", "adminsOnly: " + t); }
                    final boolean done = ok;
                    runOnUiThread(() -> {
                        adminsOnlySwitch.setEnabled(true);
                        if (done) {
                            Toast.makeText(this, checked ? R.string.group_admins_only_on : R.string.group_admins_only_off, Toast.LENGTH_SHORT).show();
                        } else {
                            bindingAdminsOnly = true;
                            adminsOnlySwitch.setChecked(!checked);
                            bindingAdminsOnly = false;
                            Toast.makeText(this, R.string.group_admins_only_failed, Toast.LENGTH_SHORT).show();
                        }
                    });
                }, "room-admins-only").start();
            });
        }

        slowModeCard = findViewById(R.id.slowModeCard);
        slowModeValue = findViewById(R.id.slowModeValue);
        permissionsCard = findViewById(R.id.permissionsCard);
        removedUsersCard = findViewById(R.id.removedUsersCard);
        if (slowModeCard != null) slowModeCard.setVisibility(View.GONE);
        if (permissionsCard != null) permissionsCard.setVisibility(View.GONE);
        if (removedUsersCard != null) removedUsersCard.setVisibility(View.GONE);
        if (slowModeCard != null) slowModeCard.setOnClickListener(v -> showSlowModeDialog());
        if (permissionsCard != null) permissionsCard.setOnClickListener(v -> {
            android.content.Intent pi = new android.content.Intent(this, GroupPermissionsActivity.class);
            pi.putExtra(GroupPermissionsActivity.EXTRA_JID, roomJid);
            pi.putExtra(GroupPermissionsActivity.EXTRA_EDIT, roomOwner);
            startActivity(pi);
        });
        if (removedUsersCard != null) removedUsersCard.setOnClickListener(v -> {
            android.content.Intent ri = new android.content.Intent(this, RemovedUsersActivity.class);
            ri.putExtra(RemovedUsersActivity.EXTRA_ROOM, roomJid);
            startActivity(ri);
        });
        bindSlowModeValue();

        channelUsername = findViewById(R.id.channelUsername);
        channelPublicLink = findViewById(R.id.channelPublicLink);
        inviteLinksCard = findViewById(R.id.inviteLinksCard);
        inviteLinkList = findViewById(R.id.inviteLinkList);
        if (inviteLinksCard != null) inviteLinksCard.setVisibility(View.GONE);
        bindAddress();

        signatureCard = findViewById(R.id.signatureCard);
        signatureSwitch = findViewById(R.id.signatureSwitch);
        protectedCard = findViewById(R.id.protectedCard);
        protectedSwitch = findViewById(R.id.protectedSwitch);
        if (signatureCard != null) signatureCard.setVisibility(View.GONE);
        if (protectedCard != null) protectedCard.setVisibility(View.GONE);
        commentsCard = findViewById(R.id.commentsCard);
        commentsSwitch = findViewById(R.id.commentsSwitch);
        if (commentsCard != null) commentsCard.setVisibility(View.GONE);
        autoDeleteLabel = findViewById(R.id.autoDeleteLabel);
        if (autoDeleteLabel != null) autoDeleteLabel.setEnabled(false);
        roomAppsCard = findViewById(R.id.roomAppsCard);
        roomAppsList = findViewById(R.id.roomAppsList);
        addRoomAppButton = findViewById(R.id.addRoomAppButton);
        if (roomAppsCard != null) roomAppsCard.setVisibility(View.GONE);
        if (addRoomAppButton != null) {
            addRoomAppButton.setOnClickListener(v -> showAddRoomAppDialog());
        }
        roomWidgetsCard = findViewById(R.id.roomWidgetsCard);
        roomWidgetsList = findViewById(R.id.roomWidgetsList);
        addRoomWidgetButton = findViewById(R.id.addRoomWidgetButton);
        if (roomWidgetsCard != null) roomWidgetsCard.setVisibility(View.GONE);
        if (addRoomWidgetButton != null) {
            addRoomWidgetButton.setOnClickListener(v -> showAddRoomWidgetDialog());
        }
        if (signatureSwitch != null) {
            signatureSwitch.setChecked(ChannelSettings.signatureEnabled(this, roomJid));
            signatureSwitch.setOnCheckedChangeListener((btn, checked) ->
                    ChannelSettings.setSignatureEnabled(this, roomJid, checked));
        }
        if (protectedSwitch != null) {
            protectedSwitch.setChecked(ChannelSettings.protectedChannel(this, roomJid));
            protectedSwitch.setOnCheckedChangeListener((btn, checked) ->
                    ChannelSettings.setProtectedChannel(this, roomJid, checked));
        }
        if (commentsSwitch != null) {
            styleSwitch(commentsSwitch);
            commentsSwitch.setChecked(ChannelSettings.commentsEnabled(this, roomJid));
            commentsSwitch.setOnCheckedChangeListener((btn, checked) -> {
                if (bindingComments) return;
                commentsSwitch.setEnabled(false);
                new Thread(() -> {
                    boolean ok = false;
                    try { ok = xmpp.setChannelCommentsEnabled(roomJid, checked); }
                    catch (Throwable t) { DiagLog.w("COMMENT", "toggle failed: " + t); }
                    final boolean done = ok;
                    runOnUiThread(() -> {
                        commentsSwitch.setEnabled(true);
                        if (done) {
                            Toast.makeText(this, checked ? R.string.channel_comments_on : R.string.channel_comments_off,
                                    Toast.LENGTH_SHORT).show();
                        } else {
                            bindingComments = true;
                            commentsSwitch.setChecked(!checked);
                            bindingComments = false;
                            Toast.makeText(this, R.string.channel_comments_failed, Toast.LENGTH_SHORT).show();
                        }
                    });
                }, "channel-comments").start();
            });
        }
        bindAutoDelete();
        if (autoDeleteLabel != null) autoDeleteLabel.setOnClickListener(v -> showAutoDeleteDialog());
        View roleMatrixRow = findViewById(R.id.roleMatrixRow);
        if (roleMatrixRow != null) roleMatrixRow.setOnClickListener(v -> showRolesDialog());
        View channelQrRow = findViewById(R.id.channelQrRow);
        // The QR encodes this room's public link — label it as the room's QR,
        // never "my QR" (that string belongs to the human profile).
        TextView channelQrLabel = findViewById(R.id.channelQrLabel);
        if (channelQrLabel != null) {
            channelQrLabel.setText(isGroupRoom
                    ? R.string.room_qr_group : R.string.room_qr_channel);
        }
        if (channelQrRow != null) {
            channelQrRow.setOnClickListener(v -> {
                String slug = ChannelAddress.username(this, roomJid);
                if (slug.isEmpty()) return;
                String nm = XmppManager.displayName(roomJid);
                com.haligali.messenger.util.QrUtil.show(this,
                        nm != null && !nm.isEmpty() ? nm : "@" + slug,
                        ChannelAddress.publicLink(this, roomJid));
            });
        }
        findViewById(R.id.copyPublicLink).setOnClickListener(
                v -> copyText(ChannelAddress.publicLink(this, roomJid)));
        findViewById(R.id.createInviteLink).setOnClickListener(v -> showCreateLinkDialog());
        renderInviteLinks();

        applyRoleUi();

        bindAvatar();
        loadMembers();

        if (getIntent().getBooleanExtra(EXTRA_INVITE, false)) {
            findViewById(R.id.channelRoot).post(this::openInviteScreen);
        }
    }

    /** Load saved tags from SharedPreferences and display as chips. */
    private void loadTagsAsChips() {
        List<String> savedTags = ChannelSettings.tags(this, roomJid);
        if (savedTags != null && !savedTags.isEmpty()) {
            for (String tag : savedTags) {
                addTagChip(tag);
            }
        }
        // Set up new tag input
        newTagInput.setOnKeyListener((v, keyCode, event) -> {
            if (event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
                if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                    addTagFromInput();
                    return true;
                }
            }
            return false;
        });
        newTagInput.setOnEditorActionListener((textView, actionId, keyEvent) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                addTagFromInput();
                return true;
            }
            return false;
        });
    }

    /** Add a tag as a chip display. */
    private void addTagChip(String tag) {
        if (tag == null || tag.isEmpty()) return;
        Chip chip = new Chip(this);
        chip.setText(tag);
        chip.setCloseIconEnabled(true);
        chip.setOnCloseIconClickListener(v -> {
            chipTags.removeView(chip);
            ChannelSettings.setTags(this, roomJid, removeTagFromList(ChannelSettings.tags(this, roomJid), tag));
        });
        chipTags.addView(chip);
    }

    /** Remove a tag from the list and return the remaining tags. */
    private static List<String> removeTagFromList(List<String> tags, String tagToRemove) {
        List<String> result = new ArrayList<>();
        for (String tag : tags) {
            if (!tag.equals(tagToRemove)) result.add(tag);
        }
        return result;
    }

    /** Parse the input field, add # if missing, and add as a chip. */
    private void addTagFromInput() {
        String input = newTagInput.getText().toString().trim();
        if (input.isEmpty()) return;
        // Auto-add # if missing
        if (!input.startsWith("#")) input = "#" + input;
        // Parse using SearchTokens to normalize
        List<String> parsed = com.haligali.messenger.util.SearchTokens.parseTagInput(input);
        if (parsed.isEmpty()) return;
        String tag = parsed.get(0);
        // Avoid duplicates
        List<String> existing = ChannelSettings.tags(this, roomJid);
        if (existing.contains(tag)) {
            newTagInput.setText("");
            return;
        }
        // Add the tag
        addTagChip(tag);
        List<String> newTags = new ArrayList<>(existing);
        newTags.add(tag);
        ChannelSettings.setTags(this, roomJid, newTags);
        newTagInput.setText("");
    }

    private void bindAvatar() {
        // setImage handles animated GIFs first, then static bitmaps; relying
        // on BitmapFactory alone could show the initial letter for a valid GIF.
        boolean hasPhoto = AvatarStore.setImage(avatarPhoto, this, roomJid);
        if (hasPhoto) {
            avatarPhoto.setVisibility(View.VISIBLE);
            avatarLetter.setVisibility(View.GONE);
        } else {
            avatarPhoto.setVisibility(View.GONE);
            avatarLetter.setVisibility(View.VISIBLE);
            String letter = XmppManager.displayName(title);
            avatarLetter.setText(letter.isEmpty() ? "?" : letter.substring(0, 1).toUpperCase(Locale.getDefault()));
        }
        android.view.View removePhotoView = findViewById(R.id.removePhoto);
        if (removePhotoView != null) {
            removePhotoView.setVisibility(roomOwner && hasPhoto ? View.VISIBLE : View.GONE);
        }
    }

    /** Remove the room photo everywhere: server copy first (owner only), then local cache. */
    private void removePhoto() {
        if (!roomOwner) return;
        new Thread(() -> {
            boolean ok = false;
            try { ok = xmpp.removeRoomAvatar(roomJid); } catch (Throwable t) {
                DiagLog.w("CHANNEL", "photo remove failed: " + t);
            }
            final boolean done = ok;
            runOnUiThread(() -> {
                if (done) {
                    AvatarStore.delete(this, roomJid);
                    ChannelSettings.setAvatar(this, roomJid, "");
                    try {
                        com.haligali.messenger.data.ChatStore.setStatus(
                                roomJid, com.haligali.messenger.data.ChatStore.getStatus(roomJid));
                    } catch (Throwable ignored) {}
                    bindAvatar();
                    Toast.makeText(this, R.string.room_photo_removed, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, R.string.room_photo_failed, Toast.LENGTH_SHORT).show();
                }
            });
        }, "room-photo-remove").start();
    }

    /**
     * A picked photo can be large or live in the cloud, so the full read runs
     * off the UI thread. Doing it inline froze the main thread long enough for
     * Android to kill the app while the channel photo was being added, and a
     * kill leaves no crash record in the diagnostics log.
     */
    private void onPhotoPicked(Uri uri) {
        if (!roomOwner || uri == null) return;
        final Uri pickedUri = uri;
        String path = pickedUri.getPath();
        DiagLog.i("CHANNEL", "photo picked room=" + roomJid + " path=" + path);
        new Thread(() -> {
            final byte[] picked = readPickedBytes(pickedUri);
            final boolean gif = picked != null
                    && com.haligali.messenger.util.AvatarStore.isGifBytes(picked);
            final boolean cropped = path != null && path.contains("/avatar_crop/");
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (gif) {
                    saveGifPhoto(picked);
                    return;
                }
                if (cropped) {
                    savePhoto(pickedUri);
                    return;
                }
                try {
                    android.content.Intent crop = new android.content.Intent(this, AvatarCropActivity.class);
                    crop.putExtra(AvatarCropActivity.EXTRA_URI, pickedUri.toString());
                    cropLauncher.launch(crop);
                } catch (Throwable t) {
                    DiagLog.w("CHANNEL", "photo crop launch failed: " + t);
                    savePhoto(pickedUri);
                }
            });
        }, "channel-photo-read").start();
    }

    private byte[] readPickedBytes(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                // GIFs from pickers are often 5-15 MB; keep animation instead
                // of falling through to the static cropper.
                if (bos.size() > 20 * 1024 * 1024) return null;
            }
            return bos.toByteArray();
        } catch (Throwable t) { return null; }
    }

    private void saveGifPhoto(byte[] gif) {
        new Thread(() -> {
            boolean ok = false;
            try {
                AvatarStore.saveGif(this, roomJid, gif);
                ChannelSettings.setAvatar(this, roomJid, "local");
                ok = true;
                boolean published = false;
                try { published = xmpp.publishRoomAvatar(roomJid, gif); } catch (Throwable t) {
                    DiagLog.w("CHANNEL", "gif photo publish failed: " + t);
                }
                if (published) ChannelSettings.setAvatar(this, roomJid, "vcard");
                // Re-emit an unchanged status so chat/catalog rows rebind the
                // animated avatar immediately (static save already nudged).
                try {
                    com.haligali.messenger.data.ChatStore.setStatus(
                            roomJid, com.haligali.messenger.data.ChatStore.getStatus(roomJid));
                } catch (Throwable t) {}
            } catch (Throwable t) {
                DiagLog.w("CHANNEL", "gif photo save failed: " + t);
            }
            final boolean saved = ok;
            runOnUiThread(() -> {
                bindAvatar();
                Toast.makeText(this, saved ? R.string.room_photo_saved : R.string.room_photo_failed, Toast.LENGTH_SHORT).show();
            });
        }, "channel-gif-photo").start();
    }

    private void savePhoto(Uri uri) {
        if (!roomOwner || uri == null) return;
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = storePhoto(uri);
                DiagLog.i("CHANNEL", "photo saved room=" + roomJid + " ok=" + ok);
            } catch (Throwable t) {
                DiagLog.w("CHANNEL", "photo save failed: " + t);
            }
            final boolean saved = ok;
            runOnUiThread(() -> {
                if (saved) {
                    bindAvatar();
                    Toast.makeText(this, R.string.room_photo_saved, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, R.string.room_photo_failed, Toast.LENGTH_SHORT).show();
                }
            });
        }, "channel-photo").start();
    }

    /** Copy the picked image into the local avatar cache used by the chat list. */
    private boolean storePhoto(Uri uri) throws Exception {
        byte[] raw;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return false;
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            raw = buf.toByteArray();
        }
        Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (bmp == null) return false;
        try {
            int rotation = 0;
            try {
                androidx.exifinterface.media.ExifInterface exif =
                        new androidx.exifinterface.media.ExifInterface(new java.io.ByteArrayInputStream(raw));
                int o = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION, 1);
                if (o == 6) rotation = 90;
                else if (o == 3) rotation = 180;
                else if (o == 8) rotation = 270;
            } catch (Throwable ignored) {}
            if (rotation != 0) {
                Matrix m = new Matrix();
                m.postRotate(rotation);
                Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                if (rotated != bmp) bmp.recycle();
                bmp = rotated;
            }
            int max = 512;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w > max || h > max) {
                float k = Math.min((float) max / w, (float) max / h);
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, (int) (w * k)),
                        Math.max(1, (int) (h * k)), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)) return false;
            bmp.recycle();
            byte[] jpeg = out.toByteArray();
            AvatarStore.save(this, roomJid, jpeg);
            ChannelSettings.setAvatar(this, roomJid, "local");
            // Publish to the server room vCard so the photo shows on every
            // device/install, not only this cache. Owner-only server-side.
            // The local save still succeeds if publishing is temporarily
            // unavailable; the next settings open retries the migration.
            boolean published = false;
            try { published = xmpp.publishRoomAvatar(roomJid, jpeg); } catch (Throwable t) {
                DiagLog.w("CHANNEL", "photo publish failed: " + t);
            }
            if (published) ChannelSettings.setAvatar(this, roomJid, "vcard");
            try {
                com.haligali.messenger.data.ChatStore.setStatus(
                        roomJid, com.haligali.messenger.data.ChatStore.getStatus(roomJid));
            } catch (Throwable t) {}
            return true;
        } catch (Throwable t) {
            DiagLog.w("CHANNEL", "photo encode failed: " + t);
            return false;
        }
    }

    private void saveDescription() {
        if (!managerRole) {
            Toast.makeText(this, R.string.channel_admins_only, Toast.LENGTH_SHORT).show();
            return;
        }
        if (savingInfo) return;
        savingInfo = true;
        if (channelSaveButton != null) channelSaveButton.setEnabled(false);
        String name = title;
        if (channelNameField != null) {
            name = channelNameField.getText().toString().trim();
            if (name.isEmpty()) name = title;
        }
        String desc = RichText.toHtml(descriptionField.getText()).trim();
        desc = sanitizeDescription(desc);
        final String safeDesc = desc;
        final String safeName = name;
        // Optimistic update (remediation 4.4.2): the local copy is applied at
        // once, and these values are restored when the server rejects it.
        final String previousName = title;
        final String previousDesc = ChannelSettings.description(this, roomJid);
        final java.util.List<String> previousTags = ChannelSettings.tags(this, roomJid);
        title = safeName;
        ChannelSettings.setDescription(this, roomJid, safeDesc);
        // Tags are already saved via addTagFromInput() chips;
        // just use the current saved tags for the server update
        try { com.haligali.messenger.data.ChatStore.setTitle(roomJid, safeName); } catch (Throwable ignored) {}
        com.haligali.messenger.ui.SuccessCheckView.show(this);
        new Thread(() -> {
            boolean ok = false;
            try { ok = xmpp.updateChannelInfo(roomJid, safeName, safeDesc); }
            catch (Throwable t) { DiagLog.w("CHANNEL", "description update failed: " + t); }
            final boolean done = ok;
            runOnUiThread(() -> {
                savingInfo = false;
                if (channelSaveButton != null) channelSaveButton.setEnabled(managerRole);
                if (!done) {
                    rollbackInfo(previousName, previousDesc, previousTags);
                    return;
                }
                if (channelNameField != null) channelNameField.setEnabled(false);
                nameEditing = false;
                if (editNameBtn != null && roomOwner) editNameBtn.setVisibility(View.VISIBLE);
                // Refresh tags as chips
                if (chipTags != null) {
                    chipTags.removeAllViews();
                    List<String> savedTags = ChannelSettings.tags(this, roomJid);
                    for (String tag : savedTags) {
                        addTagChip(tag);
                    }
                }
                Toast.makeText(ChannelSettingsActivity.this, R.string.channel_saved, Toast.LENGTH_SHORT).show();
            });
            if (!ok) return;
            try { com.haligali.messenger.util.RoomTagsSync.sync(ChannelSettingsActivity.this, roomJid, com.haligali.messenger.util.ChannelSettings.tags(ChannelSettingsActivity.this, roomJid)); } catch (Throwable ignored) {}
        }, "channel-info").start();
    }

    /** Restore the previous name/description/tags after a failed server update. */
    private void rollbackInfo(String previousName, String previousDesc, java.util.List<String> previousTags) {
        if (isFinishing() || isDestroyed()) return;
        if (previousName != null && !previousName.isEmpty()) {
            title = previousName;
            try { com.haligali.messenger.data.ChatStore.setTitle(roomJid, previousName); } catch (Throwable ignored) {}
            if (channelNameField != null) channelNameField.setText(previousName);
        }
        ChannelSettings.setDescription(this, roomJid, previousDesc == null ? "" : previousDesc);
        if (previousTags != null) ChannelSettings.setTags(this, roomJid, previousTags);
        if (chipTags != null) {
            chipTags.removeAllViews();
            for (String tag : ChannelSettings.tags(this, roomJid)) {
                addTagChip(tag);
            }
        }
        if (descriptionField != null) descriptionField.setText(RichText.fromHtml(ChannelSettings.description(this, roomJid)));
        savingInfo = false;
        if (channelSaveButton != null) channelSaveButton.setEnabled(managerRole);
        Toast.makeText(this, R.string.channel_info_save_failed, Toast.LENGTH_SHORT).show();
    }

    /**
     * Allow only a small, safe subset of HTML in channel descriptions:
     * b, i, u, strong, em, code, blockquote, a (http/https href only), br, p.
     * Everything else is stripped; scripts and event handlers are removed.
     */
    private static String sanitizeDescription(String input) {
        if (input == null) return "";
        String s = input;
        // Drop dangerous blocks entirely.
        s = s.replaceAll("(?is)<script[^>]*>.*?</script>", "");
        s = s.replaceAll("(?is)<style[^>]*>.*?</style>", "");
        s = s.replaceAll("(?is)<iframe[^>]*>.*?</iframe>", "");
        s = s.replaceAll("(?is)<object[^>]*>.*?</object>", "");
        s = s.replaceAll("(?is)<embed[^>]*>", "");
        s = s.replaceAll("(?is)<form[^>]*>.*?</form>", "");
        // Remove any event handler attributes.
        s = s.replaceAll("(?i)\\s+on[a-z]+\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s>]+)", "");
        java.util.regex.Pattern tag = java.util.regex.Pattern.compile("(?is)<(/?)([a-z0-9]+)([^>]*)>");
        java.util.regex.Matcher m = tag.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String slash = m.group(1);
            String name = m.group(2).toLowerCase(java.util.Locale.ROOT);
            String attrs = m.group(3);
            boolean allowed = name.equals("b") || name.equals("i") || name.equals("u")
                    || name.equals("strong") || name.equals("em") || name.equals("code")
                    || name.equals("blockquote") || name.equals("br") || name.equals("p")
                    || name.equals("ul") || name.equals("ol") || name.equals("li")
                    || name.equals("a");
            if (!allowed) {
                m.appendReplacement(out, "");
                continue;
            }
            String replacement;
            if (name.equals("a")) {
                String href = "";
                java.util.regex.Matcher hm = java.util.regex.Pattern
                        .compile("(?i)href\\s*=\\s*(\"([^\"]*)\"|'([^']*)'|([^\\s>]+))")
                        .matcher(attrs);
                if (hm.find()) {
                    String h = hm.group(2) != null ? hm.group(2)
                            : hm.group(3) != null ? hm.group(3) : hm.group(4);
                    if (h != null) {
                        h = h.trim();
                        String low = h.toLowerCase(java.util.Locale.ROOT);
                        if (low.startsWith("http://") || low.startsWith("https://")
                                || low.startsWith("mailto:")) {
                            href = " href=\"" + h.replace("\"", "") + "\"";
                        }
                    }
                }
                replacement = "<" + slash + "a" + href + ">";
            } else {
                replacement = "<" + slash + name + ">";
            }
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        // Strip any leftover javascript:/data: schemes in text.
        String result = out.toString();
        result = result.replaceAll("(?i)javascript:", "");
        result = result.replaceAll("(?i)data:text/html", "");
        return result.trim();
    }

    private void setEncryption(boolean enabled) {
        if (!managerRole) {
            if (omemoSwitch != null) {
                omemoSwitch.setChecked(ChannelSettings.encrypted(this, roomJid));
            }
            return;
        }
        if (!enabled) {
            ChannelSettings.setEncrypted(this, roomJid, false);
            try { xmpp.sendRoomEncryptionConfig(roomJid, false); } catch (Throwable ignored) {}
            return;
        }
        omemoSwitch.setEnabled(false);
        new Thread(() -> {
            boolean ok = false;
            try { ok = xmpp.prepareChannelForOmemo(roomJid); } catch (Throwable t) {
                DiagLog.w("CHANNEL", "omemo enable failed: " + t);
            }
            final boolean ready = ok;
            runOnUiThread(() -> {
                omemoSwitch.setEnabled(true);
                if (ready) {
                    ChannelSettings.setEncrypted(this, roomJid, true);
                    try { xmpp.sendRoomEncryptionConfig(roomJid, true); } catch (Throwable ignored) {}
                    Toast.makeText(this, named(R.string.channel_encryption_enabled, R.string.group_encryption_enabled), Toast.LENGTH_SHORT).show();
                } else {
                    omemoSwitch.setChecked(false);
                    Toast.makeText(this, R.string.channel_encryption_unavailable, Toast.LENGTH_LONG).show();
                }
            });
        }, "channel-omemo").start();
    }

    /** The subscriber list changes after an invitation; refresh it on return. */
    @Override protected void onResume() {
        super.onResume();
        if (roomJid != null && !roomJid.isEmpty()) loadMembers();
    }

    /** Open the full-screen invite list: invitations only, never a direct add. */
    private void openInviteScreen() {
        if (!canInvite) {
            Toast.makeText(this, R.string.channel_admins_only, Toast.LENGTH_SHORT).show();
            return;
        }
        android.content.Intent i = new android.content.Intent(this, ChannelInviteActivity.class);
        i.putExtra(ChannelInviteActivity.EXTRA_JID, roomJid);
        i.putExtra(ChannelInviteActivity.EXTRA_TITLE, title);
        startActivity(i);
    }

    /**
     * Channel roles come from the room: owner/admin publish, subscribers read.
     * The privacy switch and admin management are owner-only, so they are
     * hidden until the role is known.
     */
    private void applyRoleUi() {
        new Thread(() -> {
            try { xmpp.joinChannel(roomJid); } catch (Throwable ignored) {}
            // Refresh the room photo (throttled in XmppManager) so a change
            // made by the owner on another device is picked up here too.
            try { xmpp.fetchRoomAvatar(roomJid); } catch (Throwable t) {}
            String role = "";
            List<String> admins = new ArrayList<>();
            try { role = xmpp.channelRole(roomJid); } catch (Throwable ignored) {}
            // Only managers may read the admin list; asking as a subscriber
            // gets "forbidden" from the server.
            if ("OWNER".equals(role) || "ADMIN".equals(role)) {
                try { admins = xmpp.channelAdmins(roomJid); } catch (Throwable ignored) {}
            }
            // One-time migration: a photo set before server-backed room
            // photos existed lives only in this device's cache. As owner,
            // publish it once so other installs see it too.
            if ("OWNER".equals(role)) {
                try {
                    byte[] local = AvatarStore.loadBytes(this, roomJid);
                    if (local != null && local.length > 0
                            && !"vcard".equals(ChannelSettings.avatar(this, roomJid))) {
                        if (xmpp.publishRoomAvatar(roomJid, local)) {
                            ChannelSettings.setAvatar(this, roomJid, "vcard");
                            DiagLog.i("CHANNEL", "migrated local room photo to server room=" + roomJid);
                        }
                    }
                } catch (Throwable t) {
                    DiagLog.w("CHANNEL", "room photo migration failed: " + t);
                }
            }
            final String r = role;
            final List<String> a = admins;
            runOnUiThread(() -> {
                // Fail closed: an unknown role (affiliation query denied, not
                // joined yet) must never present a plain subscriber as owner.
                // Managers are still recognized reliably: ChannelRoles reads the
                // own occupant affiliation from presence, which every joined
                // owner/admin carries.
                // Settings and role appointment belong to the owner.
                boolean owner = "OWNER".equals(r);
                boolean admin = owner || "ADMIN".equals(r);
                canInvite = com.haligali.messenger.util.Permissions.canInvite(r);
                if (roleLabel != null) {
                    roleLabel.setText(owner ? named(R.string.channel_role_owner, R.string.group_role_owner)
                            : admin ? named(R.string.channel_role_admin, R.string.group_role_admin)
                            : "MODERATOR".equals(r) ? R.string.tag_moderator
                            : "SUBSCRIBER".equals(r) ? named(R.string.channel_role_subscriber, R.string.group_role_member)
                            : named(R.string.channel_role_unknown, R.string.group_role_unknown));
                    roleLabel.setVisibility(View.VISIBLE);
                }
                if (privacyCard != null) {
                    privacyCard.setVisibility(owner ? View.VISIBLE : View.GONE);
                }
                managerRole = owner;
                // Basic profile fields are editable by the creator only; a plain
                // member or admin sees the room info read-only.
                if (channelNameField != null && !channelNameField.isEnabled()) channelNameField.setEnabled(false);
                if (editNameBtn != null) editNameBtn.setVisibility(owner ? View.VISIBLE : View.GONE);
                if (editAddressBtn != null) editAddressBtn.setVisibility(owner ? View.VISIBLE : View.GONE);
                if (descriptionField != null) descriptionField.setEnabled(owner);
                if (newTagInput != null) newTagInput.setEnabled(owner);
                if (channelSaveBar != null) channelSaveBar.setVisibility(owner ? View.VISIBLE : View.GONE);
                if (channelSaveButton != null) channelSaveButton.setEnabled(owner && !savingInfo);
                roomOwner = owner;
                // The server accepts room-photo changes from the owner only.
                // No badge for non-owners (etalon: permission shown by absence).
                android.view.View changePhotoView = findViewById(R.id.changePhoto);
                if (changePhotoView != null) changePhotoView.setVisibility(owner ? View.VISIBLE : View.GONE);
                bindAvatar();
                if (omemoSwitch != null) omemoSwitch.setEnabled(owner);
                if (autoDeleteLabel != null) autoDeleteLabel.setEnabled(owner);
                if (publishedCard != null) {
                    publishedCard.setVisibility(owner ? View.VISIBLE : View.GONE);
                }
                if (adminsOnlyCard != null && isGroupRoom) {
                    adminsOnlyCard.setVisibility(owner ? View.VISIBLE : View.GONE);
                }
                if (slowModeCard != null) {
                    slowModeCard.setVisibility(isGroupRoom && owner ? View.VISIBLE : View.GONE);
                }
                if (permissionsCard != null) {
                    permissionsCard.setVisibility(isGroupRoom ? View.VISIBLE : View.GONE);
                }
                if (removedUsersCard != null) {
                    removedUsersCard.setVisibility(isGroupRoom && admin ? View.VISIBLE : View.GONE);
                }
                if (addAdminButton != null) {
                    addAdminButton.setVisibility(owner ? View.VISIBLE : View.GONE);
                }
                if (inviteLinksCard != null) {
                    inviteLinksCard.setVisibility(canInvite ? View.VISIBLE : View.GONE);
                }
                if (signatureCard != null) signatureCard.setVisibility(owner && !isGroupRoom ? View.VISIBLE : View.GONE);
                if (protectedCard != null) protectedCard.setVisibility(owner && !isGroupRoom ? View.VISIBLE : View.GONE);
                if (commentsCard != null) commentsCard.setVisibility(owner && !isGroupRoom ? View.VISIBLE : View.GONE);
                if (roomAppsCard != null) {
                    roomAppsCard.setVisibility(admin ? View.VISIBLE : View.GONE);
                }
                if (roomWidgetsCard != null) {
                    // Виджеты в канале/группе добавляет только создатель.
                    roomWidgetsCard.setVisibility(owner ? View.VISIBLE : View.GONE);
                }
                if (admin) {
                    loadRoomItems();
                } else {
                    roomApps.clear();
                    roomWidgets.clear();
                    renderRoomApps();
                    renderRoomWidgets();
                }
                // A plain member does not browse the member list of a channel.
                // In groups every member sees the member list.
                android.view.View membersRow = findViewById(R.id.membersOpenRow);
                if (membersRow != null) {
                    membersRow.setVisibility((!isGroupRoom && !canInvite) ? View.GONE : View.VISIBLE);
                }
                android.view.View inviteBtn = findViewById(R.id.inviteButton);
                if (inviteBtn != null) inviteBtn.setVisibility(canInvite ? View.VISIBLE : View.GONE);
                renderAdmins(a, owner);
            });
        }, "channel-role").start();
    }

    private void renderAdmins(List<String> admins, boolean owner) {
        if (adminList == null) return;
        adminList.removeAllViews();
        String own = XmppManager.get(this).ownBareJid();
        for (String jid : admins) {
            final boolean self = own != null && own.equalsIgnoreCase(jid);
            TextView row = new TextView(this);
            String name = XmppManager.displayName(jid);
            row.setText(self ? getString(R.string.channel_admin_self, name) : name);
            row.setTextColor(getColor(R.color.text_primary));
            row.setTextSize(15);
            row.setPadding(0, 6, 0, 6);
            if (owner && !self) {
                final String target = jid;
                final String title = name;
                row.setOnClickListener(v -> confirmRevokeAdmin(target, title));
            }
            adminList.addView(row);
        }
    }

    private void confirmRevokeAdmin(String jid, String name) {
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.channel_admin_revoke_title)
                .setMessage(getString(R.string.channel_admin_revoke_confirm, name))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.channel_admin_revoke, (d, w) -> changeAdmin(jid, false))
                .show();
    }

    private void showAddAdminDialog() {
        if (!roomOwner) {
            Toast.makeText(this, R.string.channel_admins_only, Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            List<String> members = new ArrayList<>();
            List<String> admins = new ArrayList<>();
            try { members = xmpp.channelMembers(roomJid); } catch (Throwable ignored) {}
            try { admins = xmpp.channelAdmins(roomJid); } catch (Throwable ignored) {}
            final List<String> candidates = new ArrayList<>();
            for (String jid : members) {
                boolean exists = false;
                for (String a : admins) if (a.equalsIgnoreCase(jid)) { exists = true; break; }
                if (!exists) candidates.add(jid);
            }
            runOnUiThread(() -> {
                if (candidates.isEmpty()) {
                    Toast.makeText(this, R.string.channel_admin_none, Toast.LENGTH_SHORT).show();
                    return;
                }
                String[] items = new String[candidates.size()];
                for (int i = 0; i < candidates.size(); i++) {
                    items[i] = XmppManager.displayName(candidates.get(i));
                }
                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                        .setTitle(R.string.channel_admin_pick)
                        .setItems(items, (d, which) -> changeAdmin(candidates.get(which), true))
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            });
        }, "channel-admin-pick").start();
    }

    private void changeAdmin(String jid, boolean admin) {
        if (!roomOwner) {
            Toast.makeText(this, R.string.channel_admins_only, Toast.LENGTH_SHORT).show();
            return;
        }
        new Thread(() -> {
            boolean ok = false;
            try { ok = xmpp.setChannelAdmin(roomJid, jid, admin); } catch (Throwable ignored) {}
            final boolean done = ok;
            runOnUiThread(() -> {
                Toast.makeText(this, done
                                ? (admin ? R.string.channel_admin_added : R.string.channel_admin_removed)
                                : R.string.channel_admin_failed,
                        Toast.LENGTH_SHORT).show();
                applyRoleUi();
            });
        }, "channel-admin").start();
    }

    private static void styleSwitch(SwitchCompat sw) {
        if (sw == null) return;
        android.content.res.ColorStateList track = new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{sw.getContext().getColor(R.color.hg_primary),
                        sw.getContext().getColor(R.color.hg_outline)});
        sw.setTrackTintList(track);
        sw.setThumbTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE));
    }

    private void showMemberActions(String jid) {
        new Thread(() -> {
            String actor = xmpp.channelRole(roomJid);
            String target = xmpp.roomMemberRole(roomJid, jid);
            if (!com.haligali.messenger.util.Permissions.canModerateTarget(actor, target)) return;
            final boolean adm = "ADMIN".equals(target);
            List<String> labels = new ArrayList<>();
            List<Integer> actions = new ArrayList<>();
            if ("OWNER".equals(actor)) {
                labels.add(getString(adm ? R.string.room_member_remove_admin : R.string.room_member_make_admin));
                actions.add(0);
            }
            if (com.haligali.messenger.util.Permissions.canKick(actor)) {
                labels.add(getString(R.string.room_member_kick));
                actions.add(1);
            }
            if (com.haligali.messenger.util.Permissions.canBan(actor)) {
                labels.add(getString(R.string.room_member_ban));
                actions.add(2);
            }
            if (labels.isEmpty()) return;
            runOnUiThread(() -> {
                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                        .setTitle(XmppManager.displayName(jid))
                        .setItems(labels.toArray(new String[0]), (d, which) -> {
                            int action = actions.get(which);
                            if (action == 0) {
                                new Thread(() -> {
                                    boolean ok = false;
                                    try { ok = xmpp.setRoomAdmin(roomJid, jid, !adm); } catch (Throwable ignored) {}
                                    final boolean done = ok;
                                    runOnUiThread(() -> Toast.makeText(this,
                                            done ? R.string.room_member_admin_set : R.string.room_member_admin_failed,
                                            Toast.LENGTH_SHORT).show());
                                }, "room-admin").start();
                            } else {
                                new Thread(() -> {
                                    boolean ok = false;
                                    try { ok = action == 2 ? xmpp.banRoomMember(roomJid, jid)
                                            : xmpp.kickRoomMember(roomJid, jid); } catch (Throwable ignored) {}
                                    final boolean done = ok;
                                    runOnUiThread(() -> {
                                        Toast.makeText(this, done ? R.string.room_member_moderation_done
                                                : R.string.room_member_kick_failed, Toast.LENGTH_SHORT).show();
                                        if (done) loadMembers();
                                    });
                                }, "room-kick").start();
                            }
                        })
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            });
        }, "room-member-actions").start();
    }

    private void applyPrivacy(boolean isPrivate) {
        if (!roomOwner) {
            bindingPrivate = true;
            if (privateSwitch != null) privateSwitch.setChecked(!isPrivate);
            bindingPrivate = false;
            Toast.makeText(this, R.string.channel_admins_only, Toast.LENGTH_SHORT).show();
            return;
        }
        privateSwitch.setEnabled(false);
        new Thread(() -> {
            boolean ok = false;
            try { ok = xmpp.setChannelPrivate(roomJid, isPrivate); }
            catch (Throwable t) { DiagLog.w("CHANNEL", "privacy: " + t); }
            final boolean done = ok;
            runOnUiThread(() -> {
                privateSwitch.setEnabled(true);
                if (done) {
                    // Group encryption needs a members-only room, so a channel that
                    // goes back to public drops OMEMO and returns to plain text.
                    if (!isPrivate && omemoSwitch.isChecked()) {
                        omemoSwitch.setChecked(false);
                        Toast.makeText(this, named(R.string.channel_encryption_off_public, R.string.group_encryption_off_public),
                                Toast.LENGTH_LONG).show();
                    }
                    if (isPrivate && publishedSwitch != null && publishedSwitch.isChecked()) {
                        // Programmatic uncheck: guard the listener so it does
                        // not fire a second setRoomPublished on top of the
                        // explicit one below.
                        bindingPublished = true;
                        publishedSwitch.setChecked(false);
                        bindingPublished = false;
                        new Thread(() -> {
                            try { xmpp.setRoomPublished(roomJid, false); } catch (Throwable ignored) {}
                        }, "room-unpublish").start();
                    }
                    Toast.makeText(this,
                            isPrivate ? named(R.string.channel_private_on, R.string.group_private_on)
                                    : named(R.string.channel_private_off, R.string.group_private_off),
                            Toast.LENGTH_SHORT).show();
                    loadMembers();
                } else {
                    bindingPrivate = true;
                    privateSwitch.setChecked(!isPrivate);
                    bindingPrivate = false;
                    Toast.makeText(this, named(R.string.channel_private_failed, R.string.group_private_failed), Toast.LENGTH_SHORT).show();
                }
            });
        }, "channel-privacy").start();
    }

    /** @username is the room localpart unless an alias override is set. */
    private void bindAddress() {
        String username = ChannelAddress.username(this, roomJid);
        // The copied/displayed address must be @localpart, never the raw JID
        // (my@localhost). When no username override exists, take the local
        // part from the JID.
        String address;
        if (!username.isEmpty()) {
            address = "@" + username;
        } else {
            String[] parts = roomJid.split("@");
            address = (parts.length > 0) ? ("@" + parts[0]) : "@" + roomJid;
        }
        if (channelUsername != null) {
            channelUsername.setText(address);
            channelUsername.setOnClickListener(v -> copyText(address));
        }
        if (channelAddressValue != null) {
            channelAddressValue.setText(address);
            channelAddressValue.setOnClickListener(v -> copyText(address));
        }
        if (channelPublicLink != null) {
            channelPublicLink.setText(ChannelAddress.publicLink(this, roomJid));
        }
    }

    /** Deeplink alias change: validated, availability-checked, once per 30 days (local policy). */
    private void showAddressDialog() {
        if (!managerRole) {
            Toast.makeText(this, R.string.channel_admins_only, Toast.LENGTH_SHORT).show();
            return;
        }
        // House modal style (dialog_input_name + ModalUi), same as the
        // folder-name prompt: themed card, borderless cancel/save actions.
        try {
            View menu = getLayoutInflater().inflate(R.layout.dialog_input_name, null, false);
            final android.widget.PopupWindow popup = new android.widget.PopupWindow(
                    menu, android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
            popup.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            popup.setOutsideTouchable(true);
            popup.setFocusable(true);
            popup.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
            popup.setElevation(8 * getResources().getDisplayMetrics().density);
            PopupKit.close(menu, popup::dismiss);
            ((TextView) menu.findViewById(R.id.dialogTitle))
                    .setText(named(R.string.channel_address_label, R.string.group_address_label));
            final android.widget.EditText input = menu.findViewById(R.id.inputName);
            final String current = ChannelAddress.username(this, roomJid);
            input.setText(current);
            input.setSelection(current == null ? 0 : current.length());
            input.setHint("username");
            menu.findViewById(R.id.btnCancel).setOnClickListener(v -> popup.dismiss());
            android.widget.TextView ok = menu.findViewById(R.id.btnOk);
            ok.setText(R.string.channel_save);
            ok.setOnClickListener(v -> {
                String cand = input.getText().toString().trim()
                        .replaceFirst("^@+", "").toLowerCase(java.util.Locale.ROOT);
                if (cand.equals(current)) { popup.dismiss(); return; }
                if (!ChannelAddress.isValidUsername(cand)) {
                    Toast.makeText(this, R.string.channel_address_invalid, Toast.LENGTH_SHORT).show();
                    return;
                }
                long last = ChannelSettings.aliasChangedAt(this, roomJid);
                long now = System.currentTimeMillis();
                long monthMs = 30L * 24 * 3600 * 1000;
                if (last > 0 && now - last < monthMs) {
                    long days = (monthMs - (now - last) + 86399999L) / 86400000L;
                    Toast.makeText(this, getString(R.string.channel_address_wait, days), Toast.LENGTH_LONG).show();
                    return;
                }
                if (isAddressTaken(cand)) {
                    Toast.makeText(this, R.string.channel_address_taken, Toast.LENGTH_SHORT).show();
                    return;
                }
                ChannelSettings.setAlias(this, roomJid, cand, now);
                bindAddress();
                com.haligali.messenger.ui.SuccessCheckView.show(this);
                popup.dismiss();
            });
            View anchor = editAddressBtn != null ? editAddressBtn : findViewById(android.R.id.content);
            com.haligali.messenger.ui.modal.ModalUi.showCentered(this, anchor, menu, popup);
            input.requestFocus();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("CHANNEL", "address dialog failed: " + t);
        }
    }

    private boolean isAddressTaken(String candidate) {
        if (ChannelSettings.aliasTakenByOther(this, candidate, roomJid)) return true;
        // Another known room/contact already owns this localpart.
        try {
            for (com.haligali.messenger.model.Conversation chat : com.haligali.messenger.data.ChatStore.conversations()) {
                if (chat == null || roomJid != null && roomJid.equals(chat.peer)) continue;
                if (candidate.equals(ChannelAddress.username(chat.peer))) return true;
            }
        } catch (Throwable ignored) {}
        // Our own login name is taken by definition.
        try {
            if (xmpp != null && candidate.equals(xmpp.ownLocalpart())) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private void copyText(String text) {
        if (text == null || text.isEmpty()) return;
        try {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Hydra", text));
            Toast.makeText(this, R.string.channel_address_copied, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            DiagLog.w("CHANNEL", "clipboard: " + t);
        }
    }

    /** Two short pickers: link lifetime, then usage limit. */
    private void showCreateLinkDialog() {
        final int[] days = {1, 7, 30, 0};
        final String[] expiry = {
                getString(R.string.channel_link_day_one),
                getString(R.string.channel_link_week),
                getString(R.string.channel_link_month),
                getString(R.string.channel_link_forever)
        };
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.channel_link_expiry)
                .setItems(expiry, (d, which) -> showLinkUsesDialog(days[which]))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showLinkUsesDialog(final int days) {
        final int[] uses = {1, 10, 100, 0};
        final String[] labels = {
                "1", "10", "100", getString(R.string.channel_link_unlimited)
        };
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.channel_link_uses)
                .setItems(labels, (d, which) -> showLinkModeDialog(days, uses[which]))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Direct link (entry at once) or request-needed (an admin confirms). */
    private void showLinkModeDialog(final int days, final int maxUses) {
        final String[] modes = {
                getString(R.string.channel_link_mode_direct),
                getString(R.string.channel_link_mode_request)
        };
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.channel_link_mode)
                .setItems(modes, (d, which) -> createLinkAsync(days, maxUses, which == 1))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Mints the link on the server (blocking IQ off the UI thread) and caches
     *  the plaintext locally only after the server confirms. */
    private void createLinkAsync(final int days, final int maxUses, final boolean requestNeeded) {
        new Thread(() -> {
            String token = "";
            try {
                token = XmppManager.get(ChannelSettingsActivity.this)
                        .createServerInvite(roomJid, days, maxUses, requestNeeded);
            } catch (Throwable ignored) {}
            final String created = token;
            runOnUiThread(() -> {
                if (created != null && !created.isEmpty()) {
                    ChannelInviteLinks.saveServerLink(this, roomJid, created,
                            days, maxUses, requestNeeded);
                    renderInviteLinks();
                    Toast.makeText(this, R.string.channel_link_created, Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, R.string.channel_link_create_failed, Toast.LENGTH_SHORT).show();
                }
            });
        }, "invite-create").start();
    }

    private void renderInviteLinks() {
        if (inviteLinkList == null) return;
        inviteLinkList.removeAllViews();
        List<ChannelInviteLinks.Link> links = ChannelInviteLinks.list(this, roomJid);
        if (links.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.channel_link_empty);
            empty.setTextColor(getColor(R.color.text_secondary));
            empty.setTextSize(13);
            empty.setPadding(0, 4, 0, 4);
            inviteLinkList.addView(empty);
            refreshInviteLinksAsync();
            return;
        }
        final java.text.DateFormat df =
                java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT);
        for (final ChannelInviteLinks.Link link : links) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, 6, 0, 6);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);

            TextView url = new TextView(this);
            url.setText(ChannelAddress.inviteLink(roomJid, link.token));
            url.setTextColor(getColor(R.color.text_primary));
            url.setTextSize(13);
            col.addView(url);

            String limit = link.maxUses > 0
                    ? String.valueOf(link.maxUses) : getString(R.string.channel_link_unlimited);
            StringBuilder meta = new StringBuilder(
                    getString(R.string.channel_link_meta, link.uses, limit));
            if (link.expiresAt > 0L) {
                meta.append(" · ").append(getString(R.string.channel_link_expires,
                        df.format(new java.util.Date(link.expiresAt))));
            }
            if (link.requestNeeded) {
                meta.append(" · ").append(getString(R.string.channel_link_request_meta));
            }
            if (!link.usable()) {
                meta.append(" · ").append(getString(R.string.channel_link_meta_dead));
            }
            TextView metaView = new TextView(this);
            metaView.setText(meta.toString());
            metaView.setTextColor(getColor(R.color.text_secondary));
            metaView.setTextSize(12);
            col.addView(metaView);

            row.addView(col, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            if (link.usable()) {
                // QR of THIS invite link (Telegram: invite-link QR). Shown
                // only while the link is usable — revoking re-renders the
                // list without it, which invalidates the QR.
                ImageView qrBtn = new ImageView(this);
                qrBtn.setImageResource(R.drawable.ic_qr);
                qrBtn.setColorFilter(getColor(R.color.hg_primary_text));
                qrBtn.setPadding(12, 8, 0, 8);
                qrBtn.setContentDescription(getString(isGroupRoom
                        ? R.string.room_qr_group : R.string.room_qr_channel));
                qrBtn.setOnClickListener(v -> {
                    String nm = XmppManager.displayName(roomJid);
                    com.haligali.messenger.util.QrUtil.show(this,
                            nm != null && !nm.isEmpty() ? nm : roomJid,
                            ChannelAddress.inviteLink(roomJid, link.token));
                });
                row.addView(qrBtn);

                TextView revoke = new TextView(this);
                revoke.setText(R.string.channel_link_revoke);
                revoke.setTextColor(getColor(R.color.hg_primary_text));
                revoke.setTextSize(13);
                revoke.setPadding(12, 8, 0, 8);
                revoke.setOnClickListener(v -> {
                    ChannelInviteLinks.revoke(this, roomJid, link.token);
                    // Mirror the revocation server-side so the link dies everywhere.
                    new Thread(() -> {
                        try {
                            XmppManager.get(ChannelSettingsActivity.this)
                                    .revokeServerInvite(link.token);
                        } catch (Throwable ignored) {}
                    }, "invite-revoke").start();
                    renderInviteLinks();
                    Toast.makeText(this, R.string.channel_link_revoked, Toast.LENGTH_SHORT).show();
                });
                row.addView(revoke);
            }

            row.setOnClickListener(v -> copyText(link.url(roomJid) + "\n" + ChannelAddress.inviteDeeplink(roomJid, link.token)));
            row.setContentDescription(getString(R.string.channel_link_copy_hint));
            inviteLinkList.addView(row);
        }
        refreshInviteLinksAsync();
    }

    /**
     * Pulls server counters/revocations and pending join requests, then
     * re-renders when the cached links changed and appends the pending
     * section. Runs at most one round-trip at a time; the card is
     * admin-only, and the server answers forbidden to anyone else anyway.
     */
    private void refreshInviteLinksAsync() {
        if (inviteRefreshInFlight || inviteLinkList == null) return;
        if (inviteLinksCard != null && inviteLinksCard.getVisibility() != View.VISIBLE) return;
        inviteRefreshInFlight = true;
        new Thread(() -> {
            boolean changed = false;
            java.util.List<XmppManager.PendingInvite> pending = null;
            try {
                XmppManager xm = XmppManager.get(ChannelSettingsActivity.this);
                changed = ChannelInviteLinks.refreshFromServer(this, roomJid,
                        xm.listServerInvites(roomJid));
                pending = xm.listPendingInvites(roomJid);
            } catch (Throwable ignored) {}
            final boolean linksChanged = changed;
            final java.util.List<XmppManager.PendingInvite> pend = pending;
            runOnUiThread(() -> {
                inviteRefreshInFlight = false;
                if (linksChanged) {
                    renderInviteLinks();
                } else {
                    renderPendingInvites(pend);
                }
            });
        }, "invite-refresh").start();
    }

    /** Pending join requests behind request-needed links, with decisions. */
    private void renderPendingInvites(java.util.List<XmppManager.PendingInvite> pending) {
        if (inviteLinkList == null || pending == null || pending.isEmpty()) return;
        TextView header = new TextView(this);
        header.setText(R.string.channel_link_pending_title);
        header.setTextColor(getColor(R.color.text_secondary));
        header.setTextSize(12);
        header.setPadding(0, 10, 0, 4);
        inviteLinkList.addView(header);
        for (final XmppManager.PendingInvite p : pending) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, 4, 0, 4);

            TextView who = new TextView(this);
            who.setText(getString(R.string.channel_link_pending_request,
                    XmppManager.displayName(p.user)));
            who.setTextColor(getColor(R.color.text_primary));
            who.setTextSize(13);
            row.addView(who, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView approve = pendingActionButton(R.string.channel_link_approve);
            approve.setOnClickListener(v -> actOnPendingInvite(p.user, true));
            row.addView(approve);

            TextView reject = pendingActionButton(R.string.channel_link_reject);
            reject.setOnClickListener(v -> actOnPendingInvite(p.user, false));
            row.addView(reject);

            inviteLinkList.addView(row);
        }
    }

    private TextView pendingActionButton(int labelRes) {
        TextView b = new TextView(this);
        b.setText(labelRes);
        b.setTextColor(getColor(R.color.hg_primary_text));
        b.setTextSize(13);
        b.setPadding(12, 8, 0, 8);
        return b;
    }

    private void actOnPendingInvite(final String user, final boolean approve) {
        new Thread(() -> {
            boolean ok = false;
            try {
                XmppManager xm = XmppManager.get(ChannelSettingsActivity.this);
                ok = approve ? xm.approveServerInvite(roomJid, user)
                             : xm.rejectServerInvite(roomJid, user);
            } catch (Throwable ignored) {}
            final boolean done = ok;
            runOnUiThread(() -> {
                if (done) {
                    renderInviteLinks();
                } else {
                    Toast.makeText(this, R.string.channel_link_pending_failed,
                            Toast.LENGTH_SHORT).show();
                }
            });
        }, "invite-decide").start();
    }

    private void bindAutoDelete() {
        if (autoDeleteLabel == null) return;
        int sec = ChannelSettings.autoDeleteSeconds(this, roomJid);
        String label;
        if (sec <= 0) label = getString(R.string.channel_autodelete_never);
        else if (sec < 3600 * 2) label = getString(R.string.channel_autodelete_hour);
        else if (sec < 86400 * 2) label = getString(R.string.channel_autodelete_day);
        else label = getString(R.string.channel_autodelete_week);
        autoDeleteLabel.setText(label);
    }

    private void showAutoDeleteDialog() {
        final int[] vals = {0, 3600, 86400, 604800};
        final String[] labels = {
                getString(R.string.channel_autodelete_never),
                getString(R.string.channel_autodelete_hour),
                getString(R.string.channel_autodelete_day),
                getString(R.string.channel_autodelete_week)
        };
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(named(R.string.channel_autodelete, R.string.group_autodelete_label))
                .setItems(labels, (d, which) -> {
                    ChannelSettings.setAutoDeleteSeconds(this, roomJid, vals[which]);
                    bindAutoDelete();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // Telegram-style slow mode: non-admin members may post once per interval.
    private static final int[] SLOW_MODE_VALUES = {0, 10, 30, 60, 300, 900, 3600};
    private static final int[] SLOW_MODE_LABELS = {
            R.string.slow_mode_off, R.string.slow_mode_10s, R.string.slow_mode_30s,
            R.string.slow_mode_1m, R.string.slow_mode_5m, R.string.slow_mode_15m,
            R.string.slow_mode_1h
    };

    private String slowModeLabel(int seconds) {
        for (int i = 0; i < SLOW_MODE_VALUES.length; i++) {
            if (SLOW_MODE_VALUES[i] == seconds) return getString(SLOW_MODE_LABELS[i]);
        }
        return getString(R.string.slow_mode_off);
    }

    private void bindSlowModeValue() {
        if (slowModeValue == null) return;
        slowModeValue.setText(slowModeLabel(ChannelSettings.slowModeSeconds(this, roomJid)));
    }

    private void showSlowModeDialog() {
        if (!roomOwner) return;
        int current = ChannelSettings.slowModeSeconds(this, roomJid);
        final String[] labels = new String[SLOW_MODE_LABELS.length];
        int checked = 0;
        for (int i = 0; i < SLOW_MODE_LABELS.length; i++) {
            labels[i] = getString(SLOW_MODE_LABELS[i]);
            if (SLOW_MODE_VALUES[i] == current) checked = i;
        }
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.group_slow_mode_title)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    ChannelSettings.setSlowModeSeconds(this, roomJid, SLOW_MODE_VALUES[which]);
                    bindSlowModeValue();
                    d.dismiss();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Read-only role matrix: who can write, delete, pin, invite and configure. */
    private void showRolesDialog() {
        View content = getLayoutInflater().inflate(R.layout.dialog_roles, null, false);
        final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content)
                .create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        android.widget.LinearLayout header = content.findViewById(R.id.rolesHeader);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(header, dlg::dismiss);
        dlg.show();
    }

    /** Channel-worded string with its group variant when this room is a group. */
    private int named(int channelRes, int groupRes) {
        return isGroupRoom ? groupRes : channelRes;
    }


    // ---------------- room mini-apps ----------------

    /** Load apps and widgets attached to this room from the server API. */
    private void loadRoomItems() {
        final String room = roomJid;
        new Thread(() -> {
            CatalogApi.RoomApps res = null;
            try { res = CatalogApi.fetchRoomAppsSync(getApplicationContext(), room); }
            catch (Throwable t) { DiagLog.w("ROOM_APPS", "load failed: " + t); }
            final CatalogApi.RoomApps loaded = res;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (loaded == null) {
                    renderRoomApps();
                    renderRoomWidgets();
                    return;
                }
                roomApps.clear();
                roomApps.addAll(loaded.apps);
                roomWidgets.clear();
                roomWidgets.addAll(loaded.widgets);
                renderRoomApps();
                renderRoomWidgets();
            });
        }, "room-apps-load").start();
    }

    private String roomAppMeta(CatalogApi.CatalogItem item) {
        List<String> parts = new ArrayList<>();
        if (item.ratingCount > 0 && item.ratingAvg > 0) {
            parts.add(getString(R.string.bots_rating,
                    String.format(Locale.getDefault(), "%.1f", item.ratingAvg)));
        }
        if (item.installsCount > 0) {
            parts.add(getString(R.string.catalog_installs_short, item.installsCount));
        }
        parts.add(getResources().getQuantityString(
                R.plurals.bots_stats_comments, item.commentsCount, item.commentsCount));
        return TextUtils.join(" · ", parts);
    }

    /** Draw attached apps as tappable rows; managers also get a remove action. */
    private void renderRoomApps() {
        if (roomAppsList == null) return;
        roomAppsList.removeAllViews();
        if (roomApps.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.room_apps_empty);
            empty.setTextColor(getColor(R.color.text_secondary));
            empty.setTextSize(13);
            empty.setPadding(0, 4, 0, 4);
            roomAppsList.addView(empty);
            return;
        }
        final int pad = (int) (8 * getResources().getDisplayMetrics().density);
        for (final CatalogApi.CatalogItem item : roomApps) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, pad, 0, pad);
            row.setClickable(true);
            row.setFocusable(true);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView title = new TextView(this);
            title.setText(item.title == null || item.title.trim().isEmpty() ? item.id : item.title);
            title.setTextColor(getColor(R.color.text_primary));
            title.setTextAppearance(R.style.TextAppearance_HG_BodyStrong);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(title);
            TextView meta = new TextView(this);
            meta.setText(roomAppMeta(item));
            meta.setTextColor(getColor(R.color.text_secondary));
            meta.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
            meta.setSingleLine(true);
            meta.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(meta);
            row.addView(col, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView remove = new TextView(this);
            remove.setText(R.string.room_apps_remove);
            remove.setTextColor(getColor(R.color.hg_primary_text));
            remove.setTextSize(13);
            remove.setPadding(pad * 2, pad, 0, pad);
            remove.setOnClickListener(v -> changeRoomApp(item.id, false));
            row.addView(remove);
            row.setOnClickListener(v -> {
                try { openRoomItem(item); }
                catch (Throwable t) { DiagLog.w("ROOM_APPS", "open failed: " + t); }
            });
            roomAppsList.addView(row);
        }
    }

    /** Draw attached widgets as tappable rows; owner also gets a remove action. */
    private void renderRoomWidgets() {
        if (roomWidgetsList == null) return;
        roomWidgetsList.removeAllViews();
        if (roomWidgets.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.room_widgets_empty);
            empty.setTextColor(getColor(R.color.text_secondary));
            empty.setTextSize(13);
            empty.setPadding(0, 4, 0, 4);
            roomWidgetsList.addView(empty);
            return;
        }
        final int pad = (int) (8 * getResources().getDisplayMetrics().density);
        for (final CatalogApi.CatalogItem item : roomWidgets) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, pad, 0, pad);
            row.setClickable(true);
            row.setFocusable(true);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView title = new TextView(this);
            title.setText(item.title == null || item.title.trim().isEmpty() ? item.id : item.title);
            title.setTextColor(getColor(R.color.text_primary));
            title.setTextAppearance(R.style.TextAppearance_HG_BodyStrong);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(title);
            TextView meta = new TextView(this);
            meta.setText(R.string.detail_type_widget);
            meta.setTextColor(getColor(R.color.text_secondary));
            meta.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
            meta.setSingleLine(true);
            col.addView(meta);
            row.addView(col, new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            TextView remove = new TextView(this);
            remove.setText(R.string.room_apps_remove);
            remove.setTextColor(getColor(R.color.hg_primary_text));
            remove.setTextSize(13);
            remove.setPadding(pad * 2, pad, 0, pad);
            remove.setOnClickListener(v -> changeRoomItem(item.id, false, true));
            row.addView(remove);
            row.setOnClickListener(v -> {
                try { openRoomItem(item); }
                catch (Throwable t) { DiagLog.w("ROOM_APPS", "widget open failed: " + t); }
            });
            roomWidgetsList.addView(row);
        }
    }

    /** Launch an attached mini-app or widget. Widgets use their openUrl when present. */
    private void openRoomItem(CatalogApi.CatalogItem item) {
        if (item == null) return;
        String title = item.title == null || item.title.trim().isEmpty() ? item.id : item.title.trim();
        if ("widget".equalsIgnoreCase(item.type)) {
            com.haligali.messenger.miniapp.WidgetRegistry.openOrFallback(
                    this, item.id, title, item.openUrl, item.url);
        } else {
            MiniAppRegistry.openCatalogItem(this, item);
        }
    }

    /** Pick a published widget from the catalog and attach it to this room. */
    private void showAddRoomWidgetDialog() {
        // Виджеты отключены в базовой версии: добавлять в комнату нечего.
        Toast.makeText(this, R.string.room_widgets_catalog_empty, Toast.LENGTH_SHORT).show();
        if (true) return;
        new Thread(() -> {
            List<CatalogApi.CatalogItem> all = new ArrayList<>();
            try { all = CatalogApi.fetchWidgetsSync(getApplicationContext(), 100); }
            catch (Throwable t) { DiagLog.w("ROOM_APPS", "widget catalog failed: " + t); }
            final List<CatalogApi.CatalogItem> widgets = new ArrayList<>();
            for (CatalogApi.CatalogItem it : all) {
                if (it != null && "widget".equalsIgnoreCase(it.type)) widgets.add(it);
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (widgets.isEmpty()) {
                    Toast.makeText(this, R.string.room_widgets_catalog_empty, Toast.LENGTH_SHORT).show();
                    return;
                }
                String[] labels = new String[widgets.size()];
                for (int i = 0; i < widgets.size(); i++) {
                    CatalogApi.CatalogItem it = widgets.get(i);
                    String title = it.title == null || it.title.trim().isEmpty() ? it.id : it.title.trim();
                    boolean added = false;
                    for (CatalogApi.CatalogItem cur : roomWidgets) {
                        if (cur != null && cur.id.equals(it.id)) { added = true; break; }
                    }
                    labels[i] = (added ? "✓ " : "") + title;
                }
                new AlertDialog.Builder(ChannelSettingsActivity.this)
                        .setTitle(R.string.room_widgets_add)
                        .setItems(labels, (d, which) -> changeRoomItem(widgets.get(which).id, true, true))
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            });
        }, "room-widgets-catalog").start();
    }

    /** Pick a published mini-app from the catalog and attach it to this room. */
    private void showAddRoomAppDialog() {
        new Thread(() -> {
            List<CatalogApi.CatalogItem> all = new ArrayList<>();
            try { all = CatalogApi.fetchAllSync(getApplicationContext(), 100); }
            catch (Throwable t) { DiagLog.w("ROOM_APPS", "catalog failed: " + t); }
            final List<CatalogApi.CatalogItem> apps = new ArrayList<>();
            for (CatalogApi.CatalogItem it : all) {
                if (it != null && "miniapp".equalsIgnoreCase(it.type)) apps.add(it);
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (apps.isEmpty()) {
                    Toast.makeText(this, R.string.room_apps_catalog_empty, Toast.LENGTH_SHORT).show();
                    return;
                }
                String[] labels = new String[apps.size()];
                for (int i = 0; i < apps.size(); i++) {
                    CatalogApi.CatalogItem it = apps.get(i);
                    String title = it.title == null || it.title.trim().isEmpty() ? it.id : it.title.trim();
                    boolean added = false;
                    for (CatalogApi.CatalogItem cur : roomApps) {
                        if (cur != null && cur.id.equals(it.id)) { added = true; break; }
                    }
                    labels[i] = (added ? "✓ " : "") + title;
                }
                new AlertDialog.Builder(ChannelSettingsActivity.this)
                        .setTitle(R.string.room_apps_add)
                        .setItems(labels, (d, which) -> changeRoomApp(apps.get(which).id, true))
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            });
        }, "room-apps-catalog").start();
    }

    private void changeRoomItem(final String itemId, final boolean add, final boolean isWidget) {
        final String room = roomJid;
        new Thread(() -> {
            CatalogApi.RequestResult res = null;
            try { res = CatalogApi.setRoomAppSync(getApplicationContext(), room, itemId, add); }
            catch (Throwable t) { DiagLog.w("ROOM_APPS", "change failed: " + t); }
            final CatalogApi.RequestResult done = res;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (done != null && done.code >= 200 && done.code < 300) {
                    int msg = isWidget
                            ? (add ? R.string.room_widgets_added : R.string.room_widgets_removed)
                            : (add ? R.string.room_apps_added : R.string.room_apps_removed);
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                    loadRoomItems();
                } else {
                    int msg = isWidget ? R.string.room_widgets_failed : R.string.room_apps_failed;
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
                }
            });
        }, "room-apps-change").start();
    }

    private void changeRoomApp(final String itemId, final boolean add) {
        changeRoomItem(itemId, add, false);
    }

    private void loadMembers() {
        // Settings shows only the count; the full searchable list (with
        // sections for admins/participants/banned) lives in RoomMembersActivity.
        new Thread(() -> {
            List<String> members = new ArrayList<>();
            List<String> admins = new ArrayList<>();
            try { members = xmpp.channelMembers(roomJid); } catch (Throwable ignored) {}
            try { admins = xmpp.channelAdmins(roomJid); } catch (Throwable ignored) {}
            final List<String> list = members;
            final List<String> adminList = admins;
            // An invitation is not a subscription: people who have not accepted
            // yet are left out of the count.
            final List<String> pending = com.haligali.messenger.util.ChannelInviteStore.sent(this, roomJid);
            runOnUiThread(() -> {
                int accepted = 0;
                for (String jid : list) {
                    boolean waiting = false;
                    for (String p : pending) {
                        if (p.equalsIgnoreCase(jid)) { waiting = true; break; }
                    }
                    if (!waiting) accepted++;
                }
                for (String a : adminList) {
                    boolean known = false;
                    for (String jid : list) {
                        if (jid.equalsIgnoreCase(a)) { known = true; break; }
                    }
                    if (!known) accepted++;
                }
                if (memberCount != null) {
                    memberCount.setText(getResources().getQuantityString(
                            isGroupRoom ? R.plurals.channel_members_count
                                    : R.plurals.channel_subscribers_count, accepted, accepted));
                }
            });
        }, "channel-members").start();
    }
}
