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
import com.haligali.messenger.util.SpaceCloudSync;
import com.haligali.messenger.util.SpacePrefs;
import com.haligali.messenger.util.Usernames;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Spaces: named groups of channels and chats, kept on this device. */
public class CommunitiesActivity extends BaseActivity {

    private final List<CommunityStore.Community> items = new ArrayList<>();
    private ListView list;
    private TextView empty;
    private CommunityAdapter adapter;
    private boolean remoteSyncing;
    private boolean showArchived;
    private final android.os.Handler catalogHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable catalogPending;
    /** Catalog avatars being fetched right now, keyed by slug and photo version. */
    private final java.util.Set<String> catalogPhotoLoading = new java.util.HashSet<>();

    /** Photo picked in the create dialog, saved once the space exists. */
    private Uri pendingPhoto;
    private ImageView dialogPhoto;
    private View dialogLetter;
    private ActivityResultLauncher<String> photoPicker;
    private ActivityResultLauncher<android.content.Intent> photoCrop;

    private void applyPickedPhoto(android.net.Uri uri) {
        pendingPhoto = uri;
        if (dialogPhoto != null) {
            byte[] raw = readPickedBytes(uri);
            if (raw != null && com.haligali.messenger.util.AvatarStore.isGifBytes(raw)) {
                try { dialogPhoto.setImageDrawable(new com.haligali.messenger.util.GifDrawable(raw)); }
                catch (Throwable t) { dialogPhoto.setImageURI(uri); }
            } else {
                dialogPhoto.setImageURI(uri);
            }
            dialogPhoto.setVisibility(View.VISIBLE);
        }
        if (dialogLetter != null) dialogLetter.setVisibility(View.GONE);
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
        setContentView(R.layout.activity_communities);

        photoCrop = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
            if (res.getResultCode() != RESULT_OK || res.getData() == null) return;
            String path = res.getData().getStringExtra(AvatarCropActivity.EXTRA_OUT_PATH);
            if (path != null && !path.isEmpty()) applyPickedPhoto(android.net.Uri.fromFile(new java.io.File(path)));
        });
        photoPicker = registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
            if (uri == null) return;
            byte[] raw = readPickedBytes(uri);
            if (raw != null && com.haligali.messenger.util.AvatarStore.isGifBytes(raw)) {
                applyPickedPhoto(uri);
                return;
            }
            String p = uri.getPath();
            if (p == null || !p.contains("/avatar_crop/")) {
                try {
                    android.content.Intent crop = new android.content.Intent(this, AvatarCropActivity.class);
                    crop.putExtra(AvatarCropActivity.EXTRA_URI, uri.toString());
                    photoCrop.launch(crop);
                    return;
                } catch (Exception ignored) {}
            }
            applyPickedPhoto(uri);
        });

        findViewById(R.id.back).setOnClickListener(v -> BottomIsland.finishWithTransition(this));
        ImageButton add = findViewById(R.id.addCommunity);
        if (add != null) add.setOnClickListener(v -> showCreateDialog());
        ImageButton catalog = findViewById(R.id.catalogSpaces);
        if (catalog != null) catalog.setOnClickListener(v -> showCatalogDialog());
        ImageButton archive = findViewById(R.id.archiveSpaces);
        if (archive != null) archive.setOnClickListener(v -> {
            showArchived = !showArchived;
            Toast.makeText(this, showArchived ? R.string.community_archive_showing
                    : R.string.community_archive_hidden, Toast.LENGTH_SHORT).show();
            refresh();
        });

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

        BottomIsland.attach(this, BottomIsland.TAB_SPACES);
    }

    @Override
    protected void onDestroy() {
        if (catalogPending != null) catalogHandler.removeCallbacks(catalogPending);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        BottomIsland.updateBadges(this);
        if (remoteSyncing) return;
        remoteSyncing = true;
        new Thread(() -> {
            try { com.haligali.messenger.util.SpaceCloudSync.fetchJoined(this); }
            catch (Throwable ignored) {}
            try {
                android.content.Context app = getApplicationContext();
                com.haligali.messenger.data.ChatStore.init(app);
                XmppManager xm = XmppManager.get(app);
                for (CommunityStore.Community cm : CommunityStore.list(app)) {
                    if (cm == null || cm.peers == null) continue;
                    for (String peer : new ArrayList<>(cm.peers)) {
                        if (com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) {
                            xm.ensureBridgeRoom(peer);
                        }
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("SPACE",
                        "bridge rooms prepare failed: " + t);
            }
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
            if (cm.archived != showArchived) continue;
            if (SpacePrefs.isPinned(this, cm.id)) pinned.add(cm);
            else regular.add(cm);
        }
        java.util.Collections.sort(pinned, (a, b) ->
                (a.name == null ? "" : a.name).compareToIgnoreCase(b.name == null ? "" : b.name));
        java.util.Collections.sort(regular, (a, b) ->
                (a.name == null ? "" : a.name).compareToIgnoreCase(b.name == null ? "" : b.name));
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
                getString(cm.archived ? R.string.community_unarchive_space : R.string.community_archive_space),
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
                    } else if (which == 2) {
                        CommunityStore.setArchived(this, cm.id, !cm.archived);
                        Toast.makeText(this, cm.archived ? R.string.community_space_unarchived
                                : R.string.community_space_archived, Toast.LENGTH_SHORT).show();
                        refresh();
                    } else {
                        confirmDelete(cm);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showCatalogDialog() {
        View content = getLayoutInflater().inflate(R.layout.dialog_space_catalog, null, false);
        final androidx.appcompat.app.AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content)
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        com.haligali.messenger.ui.modal.ModalUi.styleCard(content);
        com.haligali.messenger.ui.modal.ModalUi.addCloseButton(
                content.findViewById(R.id.catalogHeader), dialog::dismiss);

        android.widget.EditText search = content.findViewById(R.id.catalogSearch);
        android.view.View progress = content.findViewById(R.id.catalogProgress);
        TextView status = content.findViewById(R.id.catalogStatus);
        android.widget.ListView listView = content.findViewById(R.id.catalogList);
        final List<JSONObject> rows = new ArrayList<>();
        final android.widget.BaseAdapter catalogAdapter = new android.widget.BaseAdapter() {
            @Override public int getCount() { return rows.size(); }
            @Override public Object getItem(int position) { return rows.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public android.view.View getView(int position, android.view.View convertView,
                                                       android.view.ViewGroup parent) {
                android.view.View row = convertView;
                if (row == null) row = LayoutInflater.from(CommunitiesActivity.this)
                        .inflate(R.layout.item_space_catalog, parent, false);
                bindCatalogRow(row, rows.get(position), this);
                return row;
            }
        };
        listView.setAdapter(catalogAdapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= rows.size()) return;
            String slug = rows.get(position).optString("slug", "");
            dialog.dismiss();
            openCatalogSpace(slug);
        });

        final Runnable load = new Runnable() {
            private void fetch(String query) {
                progress.setVisibility(View.VISIBLE);
                status.setVisibility(View.GONE);
                new Thread(() -> {
                    final List<JSONObject> result;
                    try {
                        result = SpaceCloudSync.fetchCatalog(getApplicationContext(), query);
                    } catch (Throwable t) {
                        runOnUiThread(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            progress.setVisibility(View.GONE);
                            status.setText(R.string.community_catalog_failed);
                            status.setVisibility(View.VISIBLE);
                        });
                        return;
                    }
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed() || !dialog.isShowing()) return;
                        progress.setVisibility(View.GONE);
                        rows.clear();
                        if (result != null) rows.addAll(result);
                        catalogAdapter.notifyDataSetChanged();
                        if (result == null) {
                            status.setText(R.string.community_catalog_failed);
                            status.setVisibility(View.VISIBLE);
                        } else if (rows.isEmpty()) {
                            status.setText(R.string.community_catalog_empty);
                            status.setVisibility(View.VISIBLE);
                        } else {
                            status.setVisibility(View.GONE);
                        }
                    });
                }, "space-catalog").start();
            }
            void runQuery() {
                String q = search.getText() == null ? "" : search.getText().toString().trim();
                fetch(q);
            }
            @Override public void run() { runQuery(); }
        };
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                if (catalogPending != null) catalogHandler.removeCallbacks(catalogPending);
                catalogPending = load;
                catalogHandler.postDelayed(load, 350);
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        search.setOnEditorActionListener((v, actionId, event) -> {
            if (catalogPending != null) catalogHandler.removeCallbacks(catalogPending);
            load.run();
            return true;
        });
        content.findViewById(R.id.catalogSearchButton).setOnClickListener(v -> {
            if (catalogPending != null) catalogHandler.removeCallbacks(catalogPending);
            load.run();
        });
        dialog.setOnShowListener(d -> load.run());
        dialog.show();
    }

    /** Draws one Element-style catalog card: avatar, name, description, size and join action. */
    private void bindCatalogRow(View row, JSONObject item, final android.widget.BaseAdapter adapter) {
        final String slug = item.optString("slug", "");
        String name = item.optString("name", "").trim();
        if (name.isEmpty()) name = slug;
        String desc = item.optString("description", "").trim();
        boolean needsApproval = "approval".equals(item.optString("joinMode", "open"));
        org.json.JSONArray peers = item.optJSONArray("peers");
        int chats = peers == null ? 0 : peers.length();
        int members = item.optInt("memberCount", 0);
        long photoVersion = item.optLong("photoUpdatedAt", 0L);

        TextView photoLetter = row.findViewById(R.id.catalogAvatar);
        ImageView photo = row.findViewById(R.id.catalogPhoto);
        TextView title = row.findViewById(R.id.catalogName);
        TextView descView = row.findViewById(R.id.catalogDescription);
        TextView meta = row.findViewById(R.id.catalogMeta);
        TextView join = row.findViewById(R.id.catalogJoin);

        if (title != null) title.setText(name);
        if (descView != null) {
            if (desc.isEmpty()) {
                descView.setVisibility(View.GONE);
            } else {
                descView.setText(desc);
                descView.setVisibility(View.VISIBLE);
            }
        }
        if (meta != null) {
            // The public catalog sends the number of chats inside. Use the
            // member count when the server provides it.
            String size = members > 0 ? getString(R.string.community_catalog_members, members)
                    : getString(R.string.community_count, chats);
            String mode = needsApproval ? getString(R.string.community_catalog_join_approval)
                    : getString(R.string.community_catalog_join_open);
            meta.setText(size + " · " + mode);
        }

        if (photo != null && photoLetter != null) {
            android.graphics.Bitmap bmp = photoVersion > 0
                    ? SpaceCloudSync.cachedPublicPhoto(slug, photoVersion) : null;
            if (bmp != null) {
                photo.setImageBitmap(bmp);
                photo.setVisibility(View.VISIBLE);
                photoLetter.setVisibility(View.GONE);
            } else {
                photo.setVisibility(View.GONE);
                String letter = CommunityUi.monogram(name);
                photoLetter.setText(letter);
                photoLetter.setTextSize(letter.codePointCount(0, letter.length()) >= 2 ? 15f : 20f);
                photoLetter.setVisibility(View.VISIBLE);
                final String key = slug + "|" + photoVersion;
                if (photoVersion > 0 && slug != null && !slug.isEmpty()
                        && !catalogPhotoLoading.contains(key)) {
                    catalogPhotoLoading.add(key);
                    new Thread(() -> {
                        SpaceCloudSync.fetchPublicPhoto(slug, photoVersion);
                        runOnUiThread(() -> {
                            catalogPhotoLoading.remove(key);
                            if (isFinishing() || isDestroyed()) return;
                            adapter.notifyDataSetChanged();
                        });
                    }, "space-catalog-photo").start();
                }
            }
        }

        if (join != null) {
            CommunityStore.Community mine = slug.isEmpty() ? null : CommunityStore.bySlug(this, slug);
            if (mine != null) {
                join.setText(R.string.community_catalog_open_space);
                join.setTextColor(androidx.core.content.ContextCompat.getColor(
                        this, R.color.hg_primary_text));
                join.setBackgroundResource(R.drawable.bg_space_join_open);
                join.setOnClickListener(v -> startActivity(CommunityActivity.intent(this, mine.id)));
            } else {
                join.setText(needsApproval ? R.string.community_request_join : R.string.community_join);
                join.setTextColor(androidx.core.content.ContextCompat.getColor(
                        this, R.color.hg_on_primary_container));
                join.setBackgroundResource(R.drawable.bg_space_join_pill);
                join.setOnClickListener(v -> joinCatalogSpace(slug, adapter));
            }
        }
    }

    /** Joins a public space straight from its catalog card, without the preview dialog. */
    private void joinCatalogSpace(String rawSlug, final android.widget.BaseAdapter adapter) {
        final String slug = Usernames.spaceSlug(rawSlug);
        if (!Usernames.isValidSpaceSlug(slug)) {
            Toast.makeText(this, R.string.community_catalog_bad_slug, Toast.LENGTH_SHORT).show();
            return;
        }
        CommunityStore.Community existing = CommunityStore.bySlug(this, slug);
        if (existing != null) {
            startActivity(CommunityActivity.intent(this, existing.id));
            return;
        }
        new Thread(() -> {
            JSONObject response = SpaceCloudSync.requestJoin(getApplicationContext(), slug, "");
            JSONObject space = response == null ? null : response.optJSONObject("space");
            boolean pending = response != null && space != null
                    && (response.optBoolean("pending", false) || space.optBoolean("pending", false));
            final CommunityStore.Community joined = !pending && space != null
                    ? CommunityStore.mergeRemote(getApplicationContext(), space) : null;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (pending) {
                    Toast.makeText(this, R.string.community_join_requested, Toast.LENGTH_LONG).show();
                    adapter.notifyDataSetChanged();
                } else if (joined == null) {
                    Toast.makeText(this, R.string.community_join_failed, Toast.LENGTH_LONG).show();
                } else {
                    refresh();
                    adapter.notifyDataSetChanged();
                    Toast.makeText(this, getString(R.string.community_joined_named, joined.name),
                            Toast.LENGTH_SHORT).show();
                    startActivity(CommunityActivity.intent(this, joined.id));
                }
            });
        }, "space-join").start();
    }

    private void openCatalogSpace(String rawSlug) {
        final String slug = Usernames.spaceSlug(rawSlug);
        if (!Usernames.isValidSpaceSlug(slug)) {
            Toast.makeText(this, R.string.community_catalog_bad_slug, Toast.LENGTH_SHORT).show();
            return;
        }
        CommunityStore.Community existing = CommunityStore.bySlug(this, slug);
        if (existing != null) {
            startActivity(CommunityActivity.intent(this, existing.id));
            return;
        }
        new Thread(() -> {
            JSONObject preview = SpaceCloudSync.preview(getApplicationContext(), slug, "");
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (preview == null) {
                    Toast.makeText(this, R.string.community_join_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                String name = preview.optString("name", "@" + slug);
                String desc = preview.optString("description", "").trim();
                org.json.JSONArray peers = preview.optJSONArray("peers");
                int count = peers == null ? 0 : peers.length();
                boolean needsApproval = "approval".equals(preview.optString("joinMode", "open"));
                String previewMessage = getString(R.string.community_join_preview, count);
                if (!desc.isEmpty()) previewMessage = desc + "\n\n" + previewMessage;
                com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                        .setTitle(getString(R.string.community_join_title, name))
                        .setMessage(previewMessage)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(needsApproval ? R.string.community_request_join
                                : R.string.community_join, (d, w) -> new Thread(() -> {
                            JSONObject response = SpaceCloudSync.requestJoin(
                                    getApplicationContext(), slug, "");
                            JSONObject space = response == null ? null : response.optJSONObject("space");
                            boolean pending = response != null && space != null
                                    && (response.optBoolean("pending", false)
                                    || space.optBoolean("pending", false));
                            final CommunityStore.Community joined = !pending && space != null
                                    ? CommunityStore.mergeRemote(getApplicationContext(), space) : null;
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                if (pending) {
                                    Toast.makeText(this, R.string.community_join_requested,
                                            Toast.LENGTH_LONG).show();
                                } else if (joined == null) {
                                    Toast.makeText(this, R.string.community_join_failed,
                                            Toast.LENGTH_LONG).show();
                                } else {
                                    refresh();
                                    startActivity(CommunityActivity.intent(this, joined.id));
                                }
                            });
                        }, "space-join").start())
                        .show();
            });
        }, "space-preview").start();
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
        final EditText descInput = content.findViewById(R.id.communityDescription);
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
            if (cm != null && descInput != null && descInput.getText() != null) {
                String descValue = descInput.getText().toString().trim();
                if (!descValue.isEmpty()) CommunityStore.setDescription(this, cm.id, descValue);
            }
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
