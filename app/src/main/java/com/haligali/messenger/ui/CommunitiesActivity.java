package com.haligali.messenger.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.CommunityStore;
import com.haligali.messenger.util.SpacePrefs;

import java.util.ArrayList;
import java.util.List;

/** Spaces: named groups of channels and chats, kept on this device. */
public class CommunitiesActivity extends AppCompatActivity {

    private final List<CommunityStore.Community> items = new ArrayList<>();
    private ListView list;
    private TextView empty;
    private CommunityAdapter adapter;
    private boolean remoteSyncing;

    /** Photo picked in the create dialog, saved once the space exists. */
    private Uri pendingPhoto;
    private ImageView dialogPhoto;
    private View dialogLetter;
    private ActivityResultLauncher<String> photoPicker;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_communities);

        photoPicker = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (uri == null) return;
            pendingPhoto = uri;
            if (dialogPhoto != null) {
                dialogPhoto.setImageURI(uri);
                dialogPhoto.setVisibility(View.VISIBLE);
            }
            if (dialogLetter != null) dialogLetter.setVisibility(View.GONE);
        });

        findViewById(R.id.back).setOnClickListener(v -> finish());
        ImageButton add = findViewById(R.id.addCommunity);
        if (add != null) add.setOnClickListener(v -> showCreateDialog());

        list = findViewById(R.id.communitiesList);
        empty = findViewById(R.id.communitiesEmpty);
        adapter = new CommunityAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= items.size()) return;
            CommunityStore.Community cm = items.get(position);
            startActivity(CommunityActivity.intent(this, cm.id));
        });
        list.setOnItemLongClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= items.size()) return true;
            showSpaceActions(items.get(position));
            return true;
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        if (remoteSyncing) return;
        remoteSyncing = true;
        new Thread(() -> {
            try { com.haligali.messenger.util.SpaceCloudSync.fetchJoined(this); }
            catch (Throwable ignored) {}
            runOnUiThread(() -> {
                remoteSyncing = false;
                if (!isFinishing() && !isDestroyed()) refresh();
            });
        }, "spaces-sync").start();
    }

    private void refresh() {
        items.clear();
        List<CommunityStore.Community> pinned = new ArrayList<>();
        List<CommunityStore.Community> regular = new ArrayList<>();
        for (CommunityStore.Community cm : CommunityStore.list(this)) {
            if (SpacePrefs.isPinned(this, cm.id)) pinned.add(cm);
            else regular.add(cm);
        }
        items.addAll(pinned);
        items.addAll(regular);
        adapter.notifyDataSetChanged();
        if (empty != null) empty.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void showSpaceActions(CommunityStore.Community cm) {
        boolean pinned = SpacePrefs.isPinned(this, cm.id);
        boolean muted = SpacePrefs.isMuted(this, cm.id);
        boolean shared = cm.slug != null && !cm.slug.isEmpty();
        boolean owner = shared && XmppManager.get(this).ownBareJid() != null
                && XmppManager.get(this).ownBareJid().equalsIgnoreCase(cm.owner == null ? "" : cm.owner);
        String removeLabel = !shared ? getString(R.string.community_delete)
                : owner ? getString(R.string.community_delete_shared)
                : getString(R.string.community_leave);
        String[] labels = new String[]{
                getString(pinned ? R.string.community_unpin_space : R.string.community_pin_space),
                getString(muted ? R.string.community_unmute_space : R.string.community_mute_space),
                removeLabel
        };
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(cm.name)
                .setItems(labels, (d, which) -> {
                    if (which == 0) {
                        boolean now = SpacePrefs.togglePinned(this, cm.id);
                        Toast.makeText(this, now ? R.string.community_space_pinned
                                : R.string.community_space_unpinned, Toast.LENGTH_SHORT).show();
                        refresh();
                    } else if (which == 1) {
                        boolean now = SpacePrefs.toggleMuted(this, cm.id);
                        Toast.makeText(this, now ? R.string.community_space_muted
                                : R.string.community_space_unmuted, Toast.LENGTH_SHORT).show();
                        refresh();
                    } else {
                        confirmDelete(cm);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showCreateDialog() {
        View content = getLayoutInflater().inflate(R.layout.dialog_community_name, null, false);
        final androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content)
                .create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(
                content.findViewById(R.id.communityHeader), dlg::dismiss);

        final EditText name = content.findViewById(R.id.communityName);
        pendingPhoto = null;
        dialogPhoto = content.findViewById(R.id.communityPhoto);
        dialogLetter = content.findViewById(R.id.communityPhotoLetter);
        View photoRow = content.findViewById(R.id.communityPhotoRow);
        if (photoRow != null) photoRow.setOnClickListener(v -> {
            try { photoPicker.launch("image/*"); } catch (Throwable ignored) {}
        });
        final TextView letter = content.findViewById(R.id.communityPhotoLetter);
        dialogLetter = letter;
        if (letter != null) letter.setText(CommunityUi.monogram(""));
        if (name != null && letter != null) {
            name.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
                @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                    if (pendingPhoto != null) return;
                    letter.setText(CommunityUi.monogram(s == null ? "" : s.toString()));
                }
                @Override public void afterTextChanged(android.text.Editable s) {}
            });
        }

        content.findViewById(R.id.communityCreate).setOnClickListener(v -> {
            String value = name == null ? "" : name.getText().toString().trim();
            if (value.isEmpty()) {
                Toast.makeText(this, R.string.community_name_hint, Toast.LENGTH_SHORT).show();
                return;
            }
            CommunityStore.Community cm = CommunityStore.create(this, value);
            if (cm != null && pendingPhoto != null) {
                String path = CommunityUi.savePhoto(this, cm.id, pendingPhoto);
                if (path != null) CommunityStore.setPhoto(this, cm.id, path);
            }
            dlg.dismiss();
            refresh();
            if (cm != null) startActivity(CommunityActivity.intent(this, cm.id));
        });
        dlg.show();
    }

    private void confirmDelete(CommunityStore.Community cm) {
        boolean shared = cm.slug != null && !cm.slug.isEmpty();
        boolean owner = shared && XmppManager.get(this).ownBareJid() != null
                && XmppManager.get(this).ownBareJid().equalsIgnoreCase(cm.owner == null ? "" : cm.owner);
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
                        refresh();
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
                            refresh();
                        });
                    }, "space-remove").start();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private final class CommunityAdapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int position) { return items.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) row = LayoutInflater.from(CommunitiesActivity.this)
                    .inflate(R.layout.item_chat, parent, false);
            return CommunityUi.bindSpaceRow(row, items.get(position), dp(1));
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
