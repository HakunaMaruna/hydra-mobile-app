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

public class CommunityRequestsActivity extends BaseActivity {
    public static final String EXTRA_COMMUNITY_ID = "communityId";

    @NonNull public static Intent intent(@NonNull android.content.Context ctx, @NonNull String communityId) {
        Intent i = new Intent(ctx, CommunityRequestsActivity.class);
        i.putExtra(EXTRA_COMMUNITY_ID, communityId);
        return i;
    }

    private String communityId;
    private final List<String> pending = new ArrayList<>();
    private final List<String> filtered = new ArrayList<>();
    private RequestsAdapter adapter;
    private TextView emptyView;
    private String query = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_community_requests);
        communityId = getIntent() != null ? getIntent().getStringExtra(EXTRA_COMMUNITY_ID) : null;
        if (communityId == null) { finish(); return; }

        findViewById(R.id.back).setOnClickListener(v -> finish());
        emptyView = findViewById(R.id.requestsEmpty);

        RecyclerView rv = findViewById(R.id.requestsRv);
        rv.setLayoutManager(new LinearLayoutManager(this));
        adapter = new RequestsAdapter();
        rv.setAdapter(adapter);

        android.widget.EditText search = findViewById(R.id.requestSearch);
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
        if (cm == null || !Permissions.canInvite(
                CommunityStore.roleOf(cm, XmppManager.get(this).ownBareJid()))) {
            finish();
            return;
        }
        pending.clear();
        pending.addAll(cm.joinRequests);
        applyFilter();
    }

    private boolean matches(String jid) {
        String needle = query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return true;
        String local = XmppManager.displayName(jid);
        return jid.toLowerCase(Locale.ROOT).contains(needle)
                || (local != null && local.toLowerCase(Locale.ROOT).contains(needle));
    }

    private void applyFilter() {
        filtered.clear();
        for (String j : pending) if (matches(j)) filtered.add(j);
        if (adapter != null) adapter.notifyDataSetChanged();
        if (emptyView != null) emptyView.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void handle(String target, boolean approve) {
        CommunityStore.Community cm = CommunityStore.get(this, communityId);
        if (cm == null || cm.slug == null || !Permissions.canInvite(
                CommunityStore.roleOf(cm, XmppManager.get(this).ownBareJid()))) return;
        final String slug = cm.slug;
        new Thread(() -> {
            CommunityStore.Community updated = approve
                    ? SpaceCloudSync.approveRequest(getApplicationContext(), slug, target)
                    : SpaceCloudSync.rejectRequest(getApplicationContext(), slug, target);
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
                load();
            });
        }, approve ? "space-approve" : "space-reject").start();
    }

    private class RequestsAdapter extends RecyclerView.Adapter<RequestsAdapter.Holder> {
        @Override public int getItemCount() { return filtered.size(); }

        @Override public Holder onCreateViewHolder(ViewGroup parent, int vt) {
            android.widget.LinearLayout row = new android.widget.LinearLayout(CommunityRequestsActivity.this);
            row.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), dp(10), dp(16), dp(10));

            android.widget.FrameLayout avatarBox = new android.widget.FrameLayout(CommunityRequestsActivity.this);
            android.widget.LinearLayout.LayoutParams avatarBoxLp = new android.widget.LinearLayout.LayoutParams(dp(40), dp(40));
            avatarBoxLp.setMarginEnd(dp(12));
            avatarBox.setLayoutParams(avatarBoxLp);
            avatarBox.setBackgroundResource(R.drawable.avatar_bg);
            TextView avatar = new TextView(CommunityRequestsActivity.this);
            avatar.setLayoutParams(new android.widget.FrameLayout.LayoutParams(dp(40), dp(40)));
            avatar.setGravity(android.view.Gravity.CENTER);
            avatar.setTextColor(getColor(R.color.white));
            avatar.setTextSize(16);
            com.haligali.messenger.util.FontPrefs.applyStyle(avatar, android.graphics.Typeface.BOLD);
            ImageView avatarPhoto = new ImageView(CommunityRequestsActivity.this);
            avatarPhoto.setLayoutParams(new android.widget.FrameLayout.LayoutParams(dp(40), dp(40)));
            avatarPhoto.setScaleType(ImageView.ScaleType.CENTER_CROP);
            avatarPhoto.setVisibility(View.GONE);
            avatarBox.addView(avatar);
            avatarBox.addView(avatarPhoto);
            row.addView(avatarBox);

            TextView name = new TextView(CommunityRequestsActivity.this);
            android.widget.LinearLayout.LayoutParams nameLp = new android.widget.LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            name.setLayoutParams(nameLp);
            name.setTextColor(getColor(R.color.text_primary));
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(name);

            android.widget.Button approve = new android.widget.Button(CommunityRequestsActivity.this);
            approve.setText(R.string.community_approve_request);
            approve.setTextSize(13);
            approve.setAllCaps(false);
            row.addView(approve);

            android.widget.Button reject = new android.widget.Button(CommunityRequestsActivity.this);
            reject.setText(R.string.community_reject_request);
            reject.setTextSize(13);
            reject.setAllCaps(false);
            row.addView(reject);

            View divider = new View(CommunityRequestsActivity.this);
            // no divider for simplicity
            return new Holder(row, name, approve, reject, avatar, avatarPhoto);
        }

        @Override public void onBindViewHolder(Holder h, int pos) {
            final String target = filtered.get(pos);
            String local = XmppManager.displayName(target);
            h.name.setText(local == null || local.isEmpty() ? target : local);
            if (h.avatar != null && h.avatarPhoto != null) {
                String seed = (local == null || local.isEmpty()) ? target : local;
                h.avatar.setText(seed.substring(0, 1).toUpperCase(Locale.getDefault()));
                android.graphics.Bitmap bmp = AvatarStore.load(CommunityRequestsActivity.this, target);
                int sys = AvatarStore.systemBotAvatarRes(target);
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
                    try { XmppManager.get(CommunityRequestsActivity.this).fetchAvatar(target); } catch (Throwable ignored) {}
                }
            }
            h.approve.setOnClickListener(v -> handle(target, true));
            h.reject.setOnClickListener(v -> handle(target, false));
        }

        class Holder extends RecyclerView.ViewHolder {
            final View row; final TextView name;
            final android.widget.Button approve; final android.widget.Button reject;
            final TextView avatar; final ImageView avatarPhoto;
            Holder(View r, TextView n, android.widget.Button a, android.widget.Button rej,
                   TextView av, ImageView ap) {
                super(r); row = r; name = n; approve = a; reject = rej; avatar = av; avatarPhoto = ap;
            }
        }
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }
}

