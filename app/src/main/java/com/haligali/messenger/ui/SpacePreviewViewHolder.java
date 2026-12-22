package com.haligali.messenger.ui;

import android.content.Context;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.RecyclerView;

import com.haligali.messenger.R;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.CommunityStore;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.EntityLinks;
import com.haligali.messenger.util.LinkPreviewFetcher;
import com.haligali.messenger.util.SpaceLinkPreview;

import org.json.JSONObject;

/**
 * Renders space preview cards (public info card / private blurred lock card)
 * extracted from {@link MessageAdapter#bindSpacePreview} as part of
 * remediation {@code 2.1.2.c}.
 * <p>
 * The holder decides public vs private by membership, fetches remote space
 * metadata asynchronously and re-binds when it arrives, never leaking private
 * metadata to non-members (fail-closed).
 */
public class SpacePreviewViewHolder extends RecyclerView.ViewHolder {
    public final View bubble;
    public final LinearLayout linkPreview;
    public final ImageView linkImage;
    public final TextView linkTitle;
    public final TextView linkDesc;
    public final TextView linkDomain;
    public final LinearLayout linkTextBlock;
    public final View spacePrivatePreview;
    public final ImageView spacePrivateImage;

    /** Invoked when the user taps the preview card. */
    public interface Listener {
        void onSpaceClicked(View anchor, String link);
    }

    private final Listener listener;
    private int bindPosition = RecyclerView.NO_POSITION;

    /** Current bind inputs, re-applied when async metadata arrives. */
    private Msg currentMsg;
    private EntityLinks.Entity currentEnt;
    private Context currentCtx;
    private boolean currentWallMode;

    public SpacePreviewViewHolder(@NonNull View itemView, Listener listener) {
        super(itemView);
        this.listener = listener;
        bubble = itemView.findViewById(R.id.bubble);
        linkPreview = itemView.findViewById(R.id.linkPreview);
        linkImage = itemView.findViewById(R.id.linkImage);
        linkTitle = itemView.findViewById(R.id.linkTitle);
        linkDesc = itemView.findViewById(R.id.linkDesc);
        linkDomain = itemView.findViewById(R.id.linkDomain);
        linkTextBlock = itemView.findViewById(R.id.linkTextBlock);
        spacePrivatePreview = itemView.findViewById(R.id.spacePrivatePreview);
        spacePrivateImage = itemView.findViewById(R.id.spacePrivateImage);
    }

    /**
     * Bind a space preview for {@code ent}. Returns {@code true} when {@code ent}
     * is a space and the preview card was set up, {@code false} otherwise.
     *
     * @param position adapter position of the bound item; used to drop stale
     *                 asynchronous callbacks after a view is rebound/recycled.
     */
    public boolean bindSpace(@NonNull Context ctx, @NonNull Msg m, boolean wallMode, @NonNull EntityLinks.Entity ent,
                             int position) {
        if (!"space".equals(ent.section)) return false;
        bindPosition = position;
        currentCtx = ctx;
        currentMsg = m;
        currentEnt = ent;
        currentWallMode = wallMode;

        reset();
        applyBubbleLayout(ctx, wallMode);
        linkPreview.setVisibility(View.VISIBLE);
        linkPreview.setBackgroundResource(m.outgoing
                ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);

        final String slug = ent.name;
        final String token = ent.token == null ? "" : ent.token;
        final String link = ent.link;

        final CommunityStore.Community local;
        CommunityStore.Community localTmp = null;
        try {
            localTmp = CommunityStore.bySlug(ctx, slug);
        } catch (Throwable t) {
            DiagLog.w("SPACE", "local space lookup failed slug=" + slug + ": " + t);
        }
        local = localTmp;
        final boolean isMember = CommunityStore.isMember(ctx, local);
        final JSONObject cached = SpaceLinkPreview.cached(slug, token);
        final String localVis = local == null || local.visibility == null ? "" : local.visibility;
        final String cachedVis = cached == null ? "" : cached.optString("visibility", "");
        final boolean initialPrivate = !isMember
                && (!token.isEmpty()
                || "private".equals(localVis) || "private".equals(cachedVis));
        if (initialPrivate) {
            bindPrivateSpaceCard(m, slug, token, cached, local);
        } else {
            bindPublicSpaceCard(m, slug, local, cached, token);
        }

        linkPreview.setOnClickListener(v -> {
            if (listener != null) listener.onSpaceClicked(v, link);
        });

        final int pos = bindPosition;
        SpaceLinkPreview.load(ctx, slug, token, preview ->
                itemView.post(() -> {
                    if (!stillCurrent(m, pos)) return;
                    if (isMember) {
                        bindPublicSpaceCard(m, slug, local, preview, token);
                        return;
                    }
                    String vis = preview == null ? "" : preview.optString("visibility", "");
                    if ("public".equals(vis)) {
                        bindPublicSpaceCard(m, slug, local, preview, token);
                    } else {
                        bindPrivateSpaceCard(m, slug, token, preview, local);
                    }
                }));
        return true;
    }

    private void reset() {
        linkPreview.setVisibility(View.GONE);
        if (linkTextBlock != null) linkTextBlock.setVisibility(View.VISIBLE);
        if (linkImage != null) {
            linkImage.setVisibility(View.GONE);
            linkImage.setImageDrawable(null);
            linkImage.setTag(null);
        }
        if (spacePrivatePreview != null) spacePrivatePreview.setVisibility(View.GONE);
        if (spacePrivateImage != null) {
            spacePrivateImage.setImageDrawable(null);
            spacePrivateImage.setTag(null);
        }
    }

    private void applyBubbleLayout(Context ctx, boolean wallMode) {
        if (bubble == null) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) bubble.getLayoutParams();
        int width = (int) (ctx.getResources().getDisplayMetrics().widthPixels
                * (wallMode ? 0.84f : 0.74f));
        lp.width = width;
        bubble.setLayoutParams(lp);
    }

    private void bindPublicSpaceCard(Msg m, String slug,
                                     CommunityStore.Community local, JSONObject remote, String token) {
        if (linkPreview == null) return;
        Context ctx = currentCtx != null ? currentCtx : linkPreview.getContext();
        if (spacePrivatePreview != null) {
            spacePrivatePreview.setVisibility(View.GONE);
            if (spacePrivateImage != null) {
                spacePrivateImage.setImageDrawable(null);
                spacePrivateImage.setTag(null);
            }
        }
        if (linkTextBlock != null) linkTextBlock.setVisibility(View.VISIBLE);
        if (linkTitle != null) {
            linkTitle.setVisibility(View.VISIBLE);
            linkTitle.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_bubble_out_text : R.color.hg_bubble_in_text));
        }
        if (linkDesc != null) {
            linkDesc.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_meta_on_primary : R.color.hg_bubble_in_meta));
        }
        if (linkDomain != null) {
            linkDomain.setVisibility(View.VISIBLE);
            linkDomain.setTextColor(ContextCompat.getColor(ctx,
                    m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_primary_text));
            linkDomain.setText("hydrachat.online");
        }
        String name = remote == null ? "" : remote.optString("name", "").trim();
        if (name.isEmpty() && local != null && local.name != null) name = local.name.trim();
        if (name.isEmpty()) name = "@" + slug;
        String desc = remote == null ? "" : remote.optString("description", "").trim();
        if (desc.isEmpty() && local != null && local.description != null) {
            desc = local.description.trim();
        }
        if (linkTitle != null) linkTitle.setText(name);
        if (linkDesc != null) {
            if (desc.isEmpty()) {
                linkDesc.setVisibility(View.GONE);
                linkDesc.setText("");
            } else {
                linkDesc.setVisibility(View.VISIBLE);
                linkDesc.setText(desc);
            }
        }
        long photoUpdatedAt = 0L;
        if (remote != null) photoUpdatedAt = remote.optLong("photoUpdatedAt", 0L);
        if (photoUpdatedAt <= 0 && local != null) photoUpdatedAt = local.photoUpdatedAt;
        if (linkImage == null) return;
        String photoToken = token == null ? "" : token;
        if (photoToken.isEmpty() && local != null
                && local.inviteToken != null && !local.inviteToken.isEmpty()) {
            photoToken = local.inviteToken;
        }
        String photoUrl = photoUpdatedAt > 0
                ? SpaceLinkPreview.photoUrl(slug, photoToken) : "";
        if (photoUrl.isEmpty()) {
            linkImage.setTag(null);
            linkImage.setImageDrawable(null);
            linkImage.setVisibility(View.GONE);
            return;
        }
        if (photoUrl.equals(linkImage.getTag())) {
            if (linkImage.getDrawable() != null) linkImage.setVisibility(View.VISIBLE);
            return;
        }
        linkImage.setTag(photoUrl);
        linkImage.setImageDrawable(null);
        linkImage.setVisibility(View.GONE);
        final int pos = bindPosition;
        final String url = photoUrl;
        LinkPreviewFetcher.loadImage(url, 640, bmp -> itemView.post(() -> {
            if (linkImage == null || !url.equals(linkImage.getTag())) return;
            if (bmp == null) {
                linkImage.setTag(null);
                return;
            }
            if (!stillCurrent(currentMsg, pos)) return;
            linkImage.setImageBitmap(bmp);
            linkImage.setVisibility(View.VISIBLE);
        }));
    }

    private void bindPrivateSpaceCard(Msg m, String slug, String token,
                                      JSONObject remote, CommunityStore.Community local) {
        if (linkPreview == null) return;
        if (linkImage != null) {
            linkImage.setImageDrawable(null);
            linkImage.setTag(null);
            linkImage.setVisibility(View.GONE);
        }
        if (linkTextBlock != null) linkTextBlock.setVisibility(View.GONE);
        if (spacePrivatePreview != null) spacePrivatePreview.setVisibility(View.VISIBLE);
        if (spacePrivateImage == null) return;

        long photoUpdatedAt = remote == null ? 0L : remote.optLong("photoUpdatedAt", 0L);
        if (photoUpdatedAt <= 0 && local != null) photoUpdatedAt = local.photoUpdatedAt;
        String photoUrl = (photoUpdatedAt > 0 && !token.isEmpty())
                ? SpaceLinkPreview.photoUrl(slug, token) : "";
        String localPath = "";
        if (photoUrl.isEmpty() && local != null && "private".equals(local.visibility)
                && local.photo != null && !local.photo.isEmpty()) {
            localPath = local.photo;
        }
        if (photoUrl.isEmpty() && localPath.isEmpty()) {
            spacePrivateImage.setTag(null);
            spacePrivateImage.setImageDrawable(null);
            return;
        }
        final String cacheKey = !photoUrl.isEmpty() ? "url:" + photoUrl : "path:" + localPath;
        if (photoUrl.equals(spacePrivateImage.getTag())) {
            if (spacePrivateImage.getDrawable() != null) spacePrivateImage.setVisibility(View.VISIBLE);
            return;
        }
        spacePrivateImage.setTag(cacheKey);
        spacePrivateImage.setImageDrawable(null);
        spacePrivateImage.setVisibility(View.GONE);
        final int pos = bindPosition;
        if (!photoUrl.isEmpty()) {
            final String url = photoUrl;
            LinkPreviewFetcher.loadImage(url, 640, bmp -> {
                final android.graphics.Bitmap blurred =
                        bmp == null ? null : SpaceLinkPreview.blurCached(cacheKey, bmp);
                itemView.post(() -> {
                    if (spacePrivateImage == null || !cacheKey.equals(spacePrivateImage.getTag())) return;
                    if (blurred == null) {
                        spacePrivateImage.setTag(null);
                        return;
                    }
                    if (!stillCurrent(m, pos)) return;
                    spacePrivateImage.setImageBitmap(blurred);
                    spacePrivateImage.setVisibility(View.VISIBLE);
                });
            });
        } else {
            final String path = localPath;
            new Thread(() -> {
                android.graphics.Bitmap blurred = null;
                try {
                    android.graphics.Bitmap src = android.graphics.BitmapFactory.decodeFile(path);
                    blurred = SpaceLinkPreview.blurCached(cacheKey, src);
                } catch (Throwable ignored) {}
                final android.graphics.Bitmap result = blurred;
                itemView.post(() -> {
                    if (spacePrivateImage == null || !cacheKey.equals(spacePrivateImage.getTag())) return;
                    if (result == null) {
                        spacePrivateImage.setTag(null);
                        return;
                    }
                    if (!stillCurrent(m, pos)) return;
                    spacePrivateImage.setImageBitmap(result);
                    spacePrivateImage.setVisibility(View.VISIBLE);
                });
            }, "space-private-blur").start();
        }
    }

    private boolean stillCurrent(Msg m, int pos) {
        if (linkPreview == null || linkPreview.getVisibility() != View.VISIBLE) return false;
        if (getBindingAdapterPosition() != pos) return false;
        Object tag = itemView.getTag();
        if (tag instanceof Msg && m.id != null) {
            String current = ((Msg) tag).id;
            if (current != null && !current.equals(m.id)) return false;
        }
        return true;
    }
}
