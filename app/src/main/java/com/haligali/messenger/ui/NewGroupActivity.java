package com.haligali.messenger.ui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.DeletedChatsStore;
import com.haligali.messenger.util.MediaStore;
import com.haligali.messenger.util.Usernames;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

import java.util.ArrayList;
import java.util.List;

/**
 * Second step of Telegram-style group creation: group name (+ optional public
 * link) for the members picked in {@link GroupMembersActivity}. Creates the
 * MUC room, invites every picked member, then opens the new group chat.
 */
public class NewGroupActivity extends BaseActivity {

    public static final String EXTRA_MEMBERS = "members";

    private EditText nameInput;
    private EditText usernameInput;
    private TextView membersSummary;
    private TextView createBtn;
    private ProgressBar progress;

    private final List<String> members = new ArrayList<>();
    private boolean creating;
    private boolean unameTouched;
    private boolean applyingSuggestion;
    private Uri pickedPhotoUri;
    private byte[] pickedGifBytes;
    private ImageView photoPreview;

    private final ActivityResultLauncher<String> pickPhoto =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) onPickedInput(uri);
            });

    private final ActivityResultLauncher<android.content.Intent> cropLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (res.getResultCode() != RESULT_OK || res.getData() == null) return;
                String path = res.getData().getStringExtra(AvatarCropActivity.EXTRA_OUT_PATH);
                if (path != null && !path.isEmpty()) onPhotoPicked(android.net.Uri.fromFile(new java.io.File(path)));
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_new_group);

        ArrayList<String> picked = getIntent() == null ? null
                : getIntent().getStringArrayListExtra(EXTRA_MEMBERS);
        if (picked != null) members.addAll(picked);

        nameInput = findViewById(R.id.name);
        usernameInput = findViewById(R.id.username);
        membersSummary = findViewById(R.id.membersSummary);
        createBtn = findViewById(R.id.create);
        progress = findViewById(R.id.progress);

        membersSummary.setText(getString(R.string.group_members_summary, members.size()));

        findViewById(R.id.back).setOnClickListener(v -> finish());

        photoPreview = findViewById(R.id.groupPhotoPreview);
        View avatarBox = findViewById(R.id.groupAvatar);
        if (avatarBox != null) {
            avatarBox.setOnClickListener(v -> pickPhoto.launch("image/*"));
        }

        nameInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                updateCreateState();
                if (!unameTouched && usernameInput != null) {
                    applyingSuggestion = true;
                    usernameInput.setText(Usernames.suggestSlug(s == null ? "" : s.toString()));
                    usernameInput.setSelection(usernameInput.getText().length());
                    applyingSuggestion = false;
                }
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        usernameInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                if (!applyingSuggestion) unameTouched = true;
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        createBtn.setOnClickListener(v -> createGroup());
        updateCreateState();
        nameInput.requestFocus();
    }

    private void onPickedInput(Uri uri) {
        byte[] raw = readRaw(uri);
        if (raw != null && com.haligali.messenger.util.AvatarStore.isGifBytes(raw)) {
            pickedGifBytes = raw;
            pickedPhotoUri = uri;
            if (photoPreview != null) {
                try { photoPreview.setImageDrawable(new com.haligali.messenger.util.GifDrawable(raw)); }
                catch (Exception ignored) {}
                photoPreview.setVisibility(View.VISIBLE);
            }
            return;
        }
        String p = uri == null ? "" : String.valueOf(uri.getPath());
        if (p != null && !p.contains("/avatar_crop/")) {
            try {
                android.content.Intent crop = new android.content.Intent(this, AvatarCropActivity.class);
                crop.putExtra(AvatarCropActivity.EXTRA_URI, uri.toString());
                cropLauncher.launch(crop);
                return;
            } catch (Exception ignored) {}
        }
        onPhotoPicked(uri);
    }

    private byte[] readRaw(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 20 * 1024 * 1024) return null;
            }
            return bos.toByteArray();
        } catch (Throwable t) { return null; }
    }

    /** Creation-flow photo (etalon: avatar + camera, optional, applied at create). */
    private void onPhotoPicked(Uri uri) {
        pickedGifBytes = null;
        pickedPhotoUri = uri;
        if (photoPreview == null) return;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                BitmapFactory.decodeStream(in, null, bounds);
            }
            int sample = 1;
            while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = Math.max(1, sample);
            Bitmap bmp;
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                bmp = BitmapFactory.decodeStream(in, null, opts);
            }
            if (bmp != null) {
                photoPreview.setImageBitmap(bmp);
                photoPreview.setVisibility(View.VISIBLE);
            }
        } catch (Throwable ignored) {}
    }

    /** Downscaled JPEG bytes for the picked photo, or null. Call off the UI thread. */
    private byte[] readImageBytes(Uri uri) {
        try {
            Uri compressed = MediaStore.compressImage(this, uri, 512, 88);
            try (InputStream in = getContentResolver().openInputStream(compressed)) {
                if (in == null) return null;
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] chunk = new byte[16 * 1024];
                int n;
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                return buf.toByteArray();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private void updateCreateState() {
        String name = nameInput.getText() == null ? "" : nameInput.getText().toString().trim();
        boolean ok = !creating && !name.isEmpty();
        createBtn.setEnabled(ok);
        createBtn.setAlpha(ok ? 1f : 0.4f);
    }

    private void createGroup() {
        if (creating) return;
        final String name = nameInput.getText() == null ? ""
                : nameInput.getText().toString().trim();
        if (name.isEmpty()) return;
        final String uname = Usernames.normalize(
                usernameInput.getText() == null ? "" : usernameInput.getText().toString());
        if (!uname.isEmpty() && !Usernames.isValid(uname)) {
            Toast.makeText(this, R.string.username_invalid, Toast.LENGTH_SHORT).show();
            return;
        }

        creating = true;
        updateCreateState();
        progress.setVisibility(View.VISIBLE);

        new Thread(() -> {
            XmppManager xm = XmppManager.get(this);
            if (!uname.isEmpty() && xm.usernameTaken(uname)) {
                runOnUiThread(() -> failCreate(getString(R.string.username_taken)));
                return;
            }
            String roomJid = xm.createGroup(name, uname.isEmpty() ? null : uname);
            final String createdRoom = roomJid;
            if (createdRoom != null && !createdRoom.isEmpty()) {
                // Creator is the room owner, so the server accepts the photo
                // right away; members fetch it on join.
                if (pickedPhotoUri != null) {
                    try {
                        byte[] img = pickedGifBytes != null ? pickedGifBytes : readImageBytes(pickedPhotoUri);
                        if (img != null && xm.publishRoomAvatar(createdRoom, img)) {
                            AvatarStore.save(this, createdRoom, img);
                            ChannelSettings.setAvatar(this, createdRoom, "vcard");
                        }
                    } catch (Throwable ignored) {}
                }
                // Open the chat first; invites go out right after on this
                // background thread. inviteToChannel waits for a server
                // reply, so with ~150 members sequential invites before
                // navigation would stall the new chat for seconds.
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    progress.setVisibility(View.GONE);
                    DeletedChatsStore.forget(this, createdRoom);
                    ChatStore.ensureThread(createdRoom, name, ChatType.GROUP);
                    ChatStore.setType(createdRoom, ChatType.GROUP);
                    setResult(RESULT_OK);
                    Toast.makeText(this, R.string.group_created, Toast.LENGTH_SHORT).show();
                    Intent i = new Intent(this, ChatKitChatActivity.class);
                    i.putExtra(ChatActivity.EXTRA_PEER, createdRoom);
                    i.putExtra(ChatActivity.EXTRA_TITLE, name);
                    startActivity(i);
                    finish();
                });
                for (String inv : members) {
                    try { xm.inviteToChannel(createdRoom, inv); } catch (Throwable ignored) {}
                }
                return;
            }
            runOnUiThread(() -> {
                if (isFinishing()) return;
                failCreate(getString(R.string.group_create_failed));
            });
        }, "create-group").start();
    }

    private void failCreate(String message) {
        if (isFinishing()) return;
        progress.setVisibility(View.GONE);
        creating = false;
        updateCreateState();
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
