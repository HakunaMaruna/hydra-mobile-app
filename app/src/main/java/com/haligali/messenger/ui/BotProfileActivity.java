package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.BotFavorites;
import com.haligali.messenger.util.ChannelAddress;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.Usernames;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.Locale;

/**
 * Bot profile opened from the bots catalog.
 * Own bots: photo, display name, description, commands, token and delete are
 * managed here (changes are sent to BotFather as the owner). Other bots are
 * read-only here, with chat and a 1-5 rating.
 */
public class BotProfileActivity extends BaseActivity {
    public static final String EXTRA_NAME = "botName";
    public static final String EXTRA_JID = "botJid";
    public static final String EXTRA_DISPLAY_NAME = "botDisplayName";
    public static final String EXTRA_OWNER = "botOwner";
    public static final String EXTRA_SYSTEM = "botSystem";
    public static final String EXTRA_DESCRIPTION = "botDescription";
    public static final String EXTRA_ABOUT = "botAbout";
    public static final String EXTRA_COMMANDS = "botCommands";
    public static final String EXTRA_CREATED = "botCreated";
    public static final String EXTRA_USERS = "botUsers";
    public static final String EXTRA_MESSAGES = "botMessages";
    public static final String EXTRA_UPDATES = "botUpdates";
    public static final String EXTRA_LAST_ACTIVE = "botLastActive";
    public static final String EXTRA_RATING_AVG = "botRatingAvg";
    public static final String EXTRA_RATING_RAW_AVG = "botRatingRawAvg";
    public static final String EXTRA_RATING_COUNT = "botRatingCount";
    public static final String EXTRA_SCORE = "botScore";
    public static final String EXTRA_TAGS = "botTags";
    public static final String EXTRA_PUBLIC = "botPublic";

    private String botName = "";
    private String botJid = "";
    private String displayName = "";
    private String owner = "";
    private boolean mine;
    private boolean botPublic = false;
    private String initialDisplayName = "";
    private String initialTags = "";

    private ImageView avatarPhoto;
    private TextView avatarLetter;
    private EditText nameField;
    private EditText descriptionField;
    private EditText aboutField;
    private EditText commandsField;
    private EditText tagsField;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final ActivityResultLauncher<String> pickPhoto =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) onPhotoPicked(uri);
            });

    private final ActivityResultLauncher<Intent> cropLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (res.getResultCode() != RESULT_OK || res.getData() == null) return;
                String path = res.getData().getStringExtra(AvatarCropActivity.EXTRA_OUT_PATH);
                if (path != null && !path.isEmpty()) onPhotoPicked(Uri.fromFile(new java.io.File(path)));
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_bot_profile);
        ChatStore.init(this);

        Intent in = getIntent();
        botName = extra(in, EXTRA_NAME);
        botJid = extra(in, EXTRA_JID);
        displayName = extra(in, EXTRA_DISPLAY_NAME);
        owner = extra(in, EXTRA_OWNER);
        if (botJid.isEmpty() && !botName.isEmpty()) botJid = botName + "@localhost";
        if (displayName.isEmpty()) displayName = botName.isEmpty() ? botJid : botName;
        initialDisplayName = displayName;

        String own = null;
        try { own = XmppManager.get(this).ownBareJid(); } catch (Throwable ignored) {}
        mine = own != null && owner != null && own.equalsIgnoreCase(owner);

        TextView title = findViewById(R.id.profileTitle);
        String at = Usernames.atName(botJid);
        if (title != null) title.setText(at.isEmpty() ? displayName : at);
        findViewById(R.id.back).setOnClickListener(v -> finish());
        // "?" opens the matching docs section in the browser for system bots.
        View helpBtn = findViewById(R.id.botHelpBtn);
        if (helpBtn != null) {
            String anchor = null;
            if ("botfather_bot".equals(botName) || "botfather".equals(botName)) anchor = "botfather";
            else if ("support".equals(botName)) anchor = "support";
            if (anchor != null) {
                helpBtn.setVisibility(View.VISIBLE);
                final String url = "https://hydrachat.online/docs/ru/bots.html#" + anchor;
                helpBtn.setOnClickListener(v -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Throwable t) {
                        Toast.makeText(this, url, Toast.LENGTH_LONG).show();
                    }
                });
            }
        }

        avatarPhoto = findViewById(R.id.avatarPhoto);
        avatarLetter = findViewById(R.id.avatar);
        if (avatarPhoto != null) {
            avatarPhoto.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View view, android.graphics.Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            avatarPhoto.setClipToOutline(true);
        }
        TextView username = findViewById(R.id.botUsername);
        final String address = at.isEmpty() ? botJid : at;
        if (username != null) username.setText(address);
        View addressPill = findViewById(R.id.botAddressPill);
        if (addressPill != null) {
            addressPill.setOnClickListener(v -> copyText(address, getString(R.string.bot_address_copied)));
        }
        final String externalLink = ChannelAddress.botLink(botJid);
        TextView external = findViewById(R.id.botExternalText);
        if (external != null) {
            external.setText(externalLink);
            external.setVisibility(externalLink.isEmpty() ? View.GONE : View.VISIBLE);
            external.setOnClickListener(v -> copyText(externalLink, getString(R.string.bot_link_copied)));
            external.setOnLongClickListener(v -> {
                if (externalLink.isEmpty()) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(externalLink)));
                    return true;
                } catch (Throwable ignored) {
                    return false;
                }
            });
        }
        botPublic = in.getBooleanExtra(EXTRA_PUBLIC, false);
        TextView tagsText = findViewById(R.id.botTagsText);
        if (tagsText != null) {
            String tags = extra(in, EXTRA_TAGS).trim();
            if (!tags.isEmpty()) {
                tagsText.setText(getString(R.string.bot_tags_prefix, tags));
                tagsText.setVisibility(View.VISIBLE);
            }
        }

        View changePhoto = findViewById(R.id.changePhoto);
        if (changePhoto != null) {
            changePhoto.setVisibility(mine ? View.VISIBLE : View.GONE);
            changePhoto.setOnClickListener(v -> pickPhoto.launch("image/*"));
        }
        if (avatarPhoto != null && mine) {
            avatarPhoto.setOnClickListener(v -> pickPhoto.launch("image/*"));
        }

        nameField = findViewById(R.id.botNameField);
        descriptionField = findViewById(R.id.botDescriptionField);
        aboutField = findViewById(R.id.botAboutField);
        commandsField = findViewById(R.id.botCommandsField);
        tagsField = findViewById(R.id.botTagsField);
        setField(nameField, displayName);
        setField(descriptionField, extra(in, EXTRA_DESCRIPTION));
        setField(aboutField, extra(in, EXTRA_ABOUT));
        setField(commandsField, extra(in, EXTRA_COMMANDS));
        initialTags = com.haligali.messenger.util.SearchTokens.joinTags(
                com.haligali.messenger.util.SearchTokens.parseTagInput(extra(in, EXTRA_TAGS)));
        setField(tagsField, initialTags);
        setFieldsEnabled(mine);

        View save = findViewById(R.id.botSaveButton);
        if (save != null) {
            save.setVisibility(mine ? View.VISIBLE : View.GONE);
            save.setOnClickListener(v -> saveProfile());
        }
        View tokenBtn = findViewById(R.id.botTokenButton);
        if (tokenBtn != null) {
            tokenBtn.setVisibility(mine ? View.VISIBLE : View.GONE);
            tokenBtn.setOnClickListener(v -> {
                new Thread(() -> {
                    boolean ok = XmppManager.get(this).sendBotFatherCommand("/token " + botName);
                    ui.post(() -> Toast.makeText(this,
                            ok ? R.string.bot_token_sent : R.string.err_no_connection, Toast.LENGTH_LONG).show());
                }, "bot-token").start();
            });
        }
        View deleteBtn = findViewById(R.id.botDeleteButton);
        if (deleteBtn != null) {
            deleteBtn.setVisibility(mine ? View.VISIBLE : View.GONE);
            deleteBtn.setOnClickListener(v -> confirmDelete());
        }

        TextView stats = findViewById(R.id.botStatsText);
        if (stats != null) {
            // Installs (distinct users) only; the old "messages sent" vanity
            // metric and zero lines are gone — absence renders as absence.
            StringBuilder sb = new StringBuilder();
            int installsCount = in.getIntExtra(EXTRA_USERS, 0);
            if (installsCount > 0) {
                sb.append(getString(R.string.bot_installs_label, installsCount));
            }
            String last = extra(in, EXTRA_LAST_ACTIVE);
            if (!last.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(getString(R.string.bot_last_active_label, last));
            }
            stats.setText(sb.length() == 0 ? getString(R.string.bot_stats_empty) : sb.toString());
        }
        double avg = in.getDoubleExtra(EXTRA_RATING_AVG, -1);
        double rawAvg = in.getDoubleExtra(EXTRA_RATING_RAW_AVG, -1);
        int ratingCount = in.getIntExtra(EXTRA_RATING_COUNT, 0);
        TextView ratingText = findViewById(R.id.botRatingText);
        if (ratingText != null) {
            ratingText.setText(ratingCount > 0 && avg >= 0
                    ? "★ " + String.format(Locale.ROOT, "%.1f", avg) + " · "
                            + getResources().getQuantityString(R.plurals.bot_ratings_count, ratingCount, ratingCount)
                    : getString(R.string.bot_no_ratings));
        }
        bindRating(rawAvg >= 0 ? rawAvg : avg, ratingCount);

        View openChat = findViewById(R.id.botOpenChatButton);
        if (openChat != null) {
            // Primary CTA: start a chat for unknown bots, plain open afterwards.
            updateOpenChatLabel();
            openChat.setOnClickListener(v -> {
                if (ChatStore.hasConversation(botJid)) {
                    openChat();
                } else {
                    addBotToSelf();
                }
            });
        }

        View favBtn = findViewById(R.id.botFavButton);
        if (favBtn != null) {
            favBtn.setVisibility(mine ? View.GONE : View.VISIBLE);
            updateFavButton((TextView) favBtn);
            favBtn.setOnClickListener(v -> {
                boolean nowFav = BotFavorites.toggle(this, botName);
                updateFavButton((TextView) favBtn);
                Toast.makeText(this, nowFav ? R.string.bot_added_to_mine
                        : R.string.bot_removed_from_mine, Toast.LENGTH_SHORT).show();
                final boolean f = nowFav;
                new Thread(() -> BotFavorites.setOnServer(this, botName, f), "bot-fav-sync").start();
            });
        }
        View publicBtn = findViewById(R.id.botPublicButton);
        if (publicBtn != null) {
            publicBtn.setVisibility(mine ? View.VISIBLE : View.GONE);
            updatePublicButton((TextView) publicBtn);
            publicBtn.setOnClickListener(v -> {
                botPublic = !botPublic;
                updatePublicButton((TextView) publicBtn);
                final boolean target = botPublic;
                final String cmd = "/public " + botName + (target ? " on" : " off");
                new Thread(() -> {
                    boolean ok = XmppManager.get(this).sendBotFatherCommand(cmd);
                    ui.post(() -> {
                        if (!ok) {
                            // Send failed (offline): revert instead of claiming
                            // a visibility change the server never saw.
                            botPublic = !target;
                            updatePublicButton((TextView) publicBtn);
                            Toast.makeText(this, R.string.err_no_connection, Toast.LENGTH_SHORT).show();
                        } else {
                            Toast.makeText(this, target ? R.string.bot_now_public
                                    : R.string.bot_now_private, Toast.LENGTH_SHORT).show();
                        }
                    });
                }, "bot-public").start();
            });
        }
        View transferBtn = findViewById(R.id.botTransferButton);
        if (transferBtn != null) {
            transferBtn.setVisibility(mine ? View.VISIBLE : View.GONE);
            transferBtn.setOnClickListener(v -> showTransferDialog());
        }

        bindAvatar();
        try { XmppManager.get(this).fetchAvatar(botJid); } catch (Throwable ignored) {}
        ui.postDelayed(() -> { if (!isFinishing() && !isDestroyed()) bindAvatar(); }, 1500);

        BottomIsland.attach(this, BottomIsland.TAB_BOTS);
    }

    private void updateOpenChatLabel() {
        View openChat = findViewById(R.id.botOpenChatButton);
        if (openChat instanceof TextView) {
            boolean added = mine || ChatStore.hasConversation(botJid);
            ((TextView) openChat).setText(added ? R.string.bot_open_chat : R.string.bot_add_self);
        }
    }

    private void updateFavButton(TextView btn) {
        if (btn == null) return;
        btn.setText(BotFavorites.isFavorite(this, botName)
                ? R.string.bot_fav_remove : R.string.bot_fav_add);
    }

    private void updatePublicButton(TextView btn) {
        if (btn == null) return;
        btn.setText(botPublic ? R.string.bot_public_hide : R.string.bot_public_show);
    }

    private void showTransferDialog() {
        final EditText input = new EditText(this);
        input.setHint(getString(R.string.bot_transfer_hint));
        input.setSingleLine(true);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad / 2, pad, pad / 2);
        try {
            com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.bot_transfer)
                .setView(input)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.bot_transfer, (d, w) -> {
                    String target = input.getText() == null ? "" : input.getText()
                            .toString().trim().toLowerCase(java.util.Locale.ROOT).replace("@", "");
                    if (target.isEmpty()) return;
                    final String cmd = "/transfer " + botName + " " + target;
                    new Thread(() -> {
                        boolean ok = XmppManager.get(this).sendBotFatherCommand(cmd);
                        ui.post(() -> Toast.makeText(this, ok ? R.string.bot_transfer_done
                                : R.string.err_no_connection, Toast.LENGTH_LONG).show());
                    }, "bot-transfer").start();
                })
                .show();
        } catch (Throwable t) {
            Toast.makeText(this, R.string.err_no_connection, Toast.LENGTH_SHORT).show();
        }
    }

    private void copyText(String text, String toast) {
        if (text == null || text.isEmpty()) return;
        try {
            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("hydra", text));
                Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
            }
        } catch (Throwable ignored) {}
    }

    private static String extra(Intent in, String key) {
        if (in == null) return "";
        String v = in.getStringExtra(key);
        return v == null ? "" : v;
    }

    private static void setField(EditText f, String v) {
        if (f != null) f.setText(v == null ? "" : v);
    }

    private void setFieldsEnabled(boolean enabled) {
        EditText[] fields = {nameField, descriptionField, aboutField, commandsField, tagsField};
        for (EditText f : fields) {
            if (f != null) {
                f.setEnabled(enabled);
                f.setAlpha(enabled ? 1f : 0.75f);
            }
        }
    }

    private void bindAvatar() {
        Bitmap bmp = AvatarStore.load(this, botJid);
        int sysAvatar = BotsActivity.systemBotAvatarRes(botName);
        if (bmp != null && avatarPhoto != null) {
            if (!AvatarStore.setImage(avatarPhoto, this, botJid)) avatarPhoto.setImageBitmap(bmp);
            avatarPhoto.setVisibility(View.VISIBLE);
            if (avatarLetter != null) avatarLetter.setVisibility(View.GONE);
        } else if (sysAvatar != 0 && avatarPhoto != null) {
            avatarPhoto.setImageResource(sysAvatar);
            avatarPhoto.setVisibility(View.VISIBLE);
            avatarPhoto.setClipToOutline(true);
            if (avatarLetter != null) avatarLetter.setVisibility(View.GONE);
        } else {
            if (avatarPhoto != null) avatarPhoto.setVisibility(View.GONE);
            if (avatarLetter != null) {
                avatarLetter.setVisibility(View.VISIBLE);
                String letter = displayName.isEmpty() ? "?" : displayName.substring(0, 1).toUpperCase(Locale.getDefault());
                avatarLetter.setText(("botfather_bot".equals(botName) || "botfather".equals(botName)) ? "🤖" : letter);
            }
        }
    }

    private void bindRating(double avg, int count) {
        int filled = count > 0 && avg >= 0 ? (int) Math.round(avg) : 0;
        int[] ids = {R.id.rate1, R.id.rate2, R.id.rate3, R.id.rate4, R.id.rate5};
        View rateTitle = findViewById(R.id.botRateTitle);
        View ratingRow = findViewById(R.id.ratingRow);
        if (rateTitle != null) rateTitle.setVisibility(mine ? View.GONE : View.VISIBLE);
        if (ratingRow != null) ratingRow.setVisibility(mine ? View.GONE : View.VISIBLE);
        for (int i = 0; i < ids.length; i++) {
            TextView star = findViewById(ids[i]);
            if (star == null) continue;
            final int value = i + 1;
            star.setTextColor(ContextCompat.getColor(this,
                    value <= filled ? R.color.hg_primary_text : R.color.text_tertiary));
            star.setOnClickListener(v -> {
                XmppManager.get(this).sendBotRating(botName, value);
                Toast.makeText(this, R.string.bot_rating_thanks, Toast.LENGTH_SHORT).show();
            });
        }
    }

    private void saveProfile() {
        final String newName = textOf(nameField);
        final String desc = textOf(descriptionField);
        final String about = textOf(aboutField);
        final String commands = textOf(commandsField);
        final java.util.List<String> newTags = com.haligali.messenger.util.SearchTokens.parseTagInput(textOf(tagsField));
        final String newTagsJoined = com.haligali.messenger.util.SearchTokens.joinTags(newTags);
        new Thread(() -> {
            XmppManager xmpp = XmppManager.get(this);
            if (!newName.isEmpty() && !newName.equals(initialDisplayName)) {
                xmpp.sendBotFatherCommand("/setname " + botName + " " + newName);
            }
            if (!desc.isEmpty()) xmpp.sendBotFatherCommand("/setdescription " + botName + " " + desc);
            if (!about.isEmpty()) xmpp.sendBotFatherCommand("/setabouttext " + botName + " " + about);
            if (!commands.isEmpty()) xmpp.sendBotFatherCommand("/setcommands " + botName + "\n" + commands);
            // Tags are the one field that may legitimately become empty:
            // send whenever the canonical value changed (empty clears).
            if (!newTagsJoined.equals(initialTags)) {
                xmpp.sendBotFatherCommand("/settags " + botName
                        + (newTagsJoined.isEmpty() ? "" : " " + newTagsJoined));
            }
            ui.post(() -> {
                if (!newName.isEmpty()) displayName = newName;
                initialDisplayName = displayName;
                initialTags = newTagsJoined;
                TextView tagsText = findViewById(R.id.botTagsText);
                if (tagsText != null) {
                    if (newTagsJoined.isEmpty()) {
                        tagsText.setVisibility(View.GONE);
                    } else {
                        tagsText.setText(getString(R.string.bot_tags_prefix, newTagsJoined));
                        tagsText.setVisibility(View.VISIBLE);
                    }
                }
                Toast.makeText(this, R.string.bot_saved_to_botfather, Toast.LENGTH_LONG).show();
            });
        }, "bot-profile-save").start();
    }

    private static String textOf(EditText f) {
        return f == null || f.getText() == null ? "" : f.getText().toString().trim();
    }

    private void confirmDelete() {
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.bot_delete_bot)
                .setMessage(R.string.bot_delete_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.bot_delete_bot, (d, w) -> {
                    new Thread(() -> {
                        boolean ok = XmppManager.get(this).sendBotFatherCommand("/revoke " + botName);
                        ui.post(() -> {
                            Toast.makeText(this, ok ? R.string.bot_deleted_sent : R.string.err_no_connection,
                                    Toast.LENGTH_LONG).show();
                            if (ok) finish();
                        });
                    }, "bot-delete").start();
                })
                .show();
    }

    private void onPhotoPicked(Uri uri) {
        byte[] picked = readPickedBytes(uri);
        if (picked != null && AvatarStore.isGifBytes(picked)) {
            new Thread(() -> {
                AvatarStore.saveGif(this, botJid, picked);
                String b64 = Base64.encodeToString(picked, Base64.NO_WRAP);
                boolean ok = XmppManager.get(this).sendBotFatherCommand("/setphoto " + botName + " " + b64);
                ui.post(() -> {
                    bindAvatar();
                    Toast.makeText(this, ok ? R.string.avatar_gif_saved : R.string.err_no_connection,
                            Toast.LENGTH_LONG).show();
                });
            }, "bot-gif-photo").start();
            return;
        }
        String p = uri == null ? "" : String.valueOf(uri.getPath());
        if (p != null && !p.contains("/avatar_crop/")) {
            try {
                Intent crop = new Intent(this, AvatarCropActivity.class);
                crop.putExtra(AvatarCropActivity.EXTRA_URI, uri.toString());
                cropLauncher.launch(crop);
                return;
            } catch (Exception ignored) {}
        }
        new Thread(() -> {
            byte[] jpeg = compressPickedImage(uri);
            if (jpeg == null || jpeg.length == 0) {
                ui.post(() -> Toast.makeText(this, R.string.photo_failed, Toast.LENGTH_SHORT).show());
                return;
            }
            AvatarStore.save(this, botJid, jpeg);
            String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
            boolean ok = XmppManager.get(this).sendBotFatherCommand("/setphoto " + botName + " " + b64);
            ui.post(() -> {
                bindAvatar();
                Toast.makeText(this, ok ? R.string.bot_photo_sent : R.string.err_no_connection,
                        Toast.LENGTH_LONG).show();
            });
        }, "bot-photo").start();
    }

    private byte[] readPickedBytes(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 4 * 1024 * 1024) return null;
            }
            return bos.toByteArray();
        } catch (Throwable t) { return null; }
    }

    private byte[] compressPickedImage(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            Bitmap bmp = BitmapFactory.decodeStream(in);
            if (bmp == null) return null;
            int max = 256;
            if (bmp.getWidth() > max || bmp.getHeight() > max) {
                float k = Math.min((float) max / bmp.getWidth(), (float) max / bmp.getHeight());
                Bitmap scaled = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, Math.round(bmp.getWidth() * k)),
                        Math.max(1, Math.round(bmp.getHeight() * k)), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            for (int quality : new int[]{85, 70, 55}) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                if (bmp.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= 64 * 1024) {
                    if (!bmp.isRecycled()) bmp.recycle();
                    return out.toByteArray();
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 50, out);
            if (!bmp.isRecycled()) bmp.recycle();
            return out.toByteArray();
        } catch (Throwable t) {
            DiagLog.w("BOTS", "photo compress failed: " + t);
            return null;
        }
    }

    /**
     * Add-to-self: roster subscription + local thread, then open the chat.
     * /start is NOT sent automatically: the chat shows the START button and
     * the user presses it when ready (Telegram-like flow).
     */
    private void addBotToSelf() {
        if (botJid == null || botJid.isEmpty()) return;
        try { XmppManager.get(this).requestFriend(botJid); } catch (Throwable ignored) {}
        ChatStore.ensureThread(botJid, displayName);
        Toast.makeText(this, R.string.bot_added, Toast.LENGTH_SHORT).show();
        openChat();
    }

    private void openChat() {
        if (botJid == null || botJid.isEmpty()) return;
        ChatStore.ensureThread(botJid, displayName);
        Intent i = new Intent(this, ChatKitChatActivity.class);
        i.putExtra(ChatActivity.EXTRA_PEER, botJid);
        i.putExtra(ChatActivity.EXTRA_TITLE, displayName);
        startActivity(i);
    }

    @Override protected void onResume() {
        super.onResume();
        bindAvatar();
        updateOpenChatLabel();
        try {
            View fb = findViewById(R.id.botFavButton);
            if (fb instanceof TextView) updateFavButton((TextView) fb);
        } catch (Throwable ignored) {}
        try { BottomIsland.updateBadges(this); } catch (Throwable ignored) {}
    }
}
