package com.haligali.messenger.ui;

import androidx.annotation.Nullable;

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
import com.haligali.messenger.util.LinkPreviewFetcher;

/**
 * Renders the web link-preview card inside a message bubble.
 * <p>
 * Extracted from {@link MessageAdapter#bindLinkPreview} as part of remediation
 * {@code 2.1.2.a}. Holds the link-preview sub-views and performs the synchronous
 * setup plus the asynchronous OG-fetch, so {@link MessageAdapter} only keeps the
 * sticker/entity/space routing.
 */
public class LinkPreviewViewHolder extends RecyclerView.ViewHolder {
    public final View bubble;
    public final LinearLayout linkPreview;
    public final ImageView linkImage;
    public final TextView linkTitle;
    public final TextView linkDesc;
    public final TextView linkDomain;
    public final LinearLayout linkTextBlock;

    /** Invoked when the user taps the preview card. */
    public interface Listener {
        void onLinkClicked(View anchor, String url);
    }

    private final Listener listener;
    private int bindPosition = RecyclerView.NO_POSITION;
    private boolean wallMode;

    public LinkPreviewViewHolder(@NonNull View itemView, Listener listener) {
        super(itemView);
        this.listener = listener;
        bubble = itemView.findViewById(R.id.bubble);
        linkPreview = itemView.findViewById(R.id.linkPreview);
        linkImage = itemView.findViewById(R.id.linkImage);
        linkTitle = itemView.findViewById(R.id.linkTitle);
        linkDesc = itemView.findViewById(R.id.linkDesc);
        linkDomain = itemView.findViewById(R.id.linkDomain);
        linkTextBlock = itemView.findViewById(R.id.linkTextBlock);
    }

    /**
     * Bind a web link preview for {@code m}. Returns {@code true} when a link was found
     * and the preview card was shown, {@code false} when there is nothing to render.
     *
     * @param link    pre-resolved link (see {@link LinkPreviewFetcher#firstLink} plus any
     *                mention fallback); {@code null} means nothing to render.
     * @param position adapter position of the item being bound, used to drop stale
     *                 asynchronous callbacks after a view is rebound/recycled.
     */
    public boolean bind(@NonNull Context ctx, @NonNull Msg m, boolean wallMode, int position, @Nullable String link) {
        bindPosition = position;
        this.wallMode = wallMode;
        reset();
        if (m.deletedForAll || link == null) return false;

        applyBubbleLayout(ctx, wallMode);
        linkPreview.setVisibility(View.VISIBLE);
        linkPreview.setBackgroundResource(m.outgoing
                ? R.drawable.bg_link_preview_out : R.drawable.bg_link_preview_in);
        setupColors(ctx, m);
        if (linkDomain != null) {
            String host = hostOf(link);
            linkDomain.setText(host != null ? host : link);
        }
        if (linkTitle != null) linkTitle.setText(link);
        if (linkDesc != null) linkDesc.setVisibility(View.GONE);
        if (linkImage != null) {
            linkImage.setMaxHeight((int) (160 * ctx.getResources().getDisplayMetrics().density));
        }

        linkPreview.setOnClickListener(v -> {
            if (listener != null) listener.onLinkClicked(v, link);
        });

        fetchOg(link);
        return true;
    }

    private void reset() {
        linkPreview.setVisibility(View.GONE);
        if (linkTextBlock != null) linkTextBlock.setVisibility(View.VISIBLE);
        if (linkImage != null) {
            linkImage.setVisibility(View.GONE);
            linkImage.setImageDrawable(null);
            linkImage.setTag(null);
            // Clear the deterministic height set on bitmap load so a recycled
            // holder does not inherit the previous photo's aspect height.
            LinearLayout.LayoutParams ilp =
                    (LinearLayout.LayoutParams) linkImage.getLayoutParams();
            if (ilp != null && ilp.height != android.view.ViewGroup.LayoutParams.WRAP_CONTENT) {
                ilp.height = android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
                linkImage.setLayoutParams(ilp);
            }
        }
    }

    private void applyBubbleLayout(Context ctx, boolean wallMode) {
        if (bubble == null) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) bubble.getLayoutParams();
        // Bridge/feed posts are full-width cards; only regular chat bubbles
        // follow the 74% column width.
        lp.width = wallMode
                ? LinearLayout.LayoutParams.MATCH_PARENT
                : (int) (ctx.getResources().getDisplayMetrics().widthPixels * 0.74f);
        bubble.setLayoutParams(lp);
    }

    private void setupColors(Context ctx, Msg m) {
        int titleColor = m.outgoing ? R.color.hg_bubble_out_text : R.color.text_primary;
        int descColor = m.outgoing ? R.color.hg_meta_on_primary : R.color.text_secondary;
        int domainColor = m.outgoing ? R.color.hg_tick_on_primary_dim : R.color.hg_primary_text;
        if (linkTitle != null)
            linkTitle.setTextColor(ContextCompat.getColor(ctx, titleColor));
        if (linkDesc != null)
            linkDesc.setTextColor(ContextCompat.getColor(ctx, descColor));
        if (linkDomain != null)
            linkDomain.setTextColor(ContextCompat.getColor(ctx, domainColor));
    }

    private static String hostOf(String link) {
        try {
            java.net.URL u = new java.net.URL(link);
            String host = u.getHost();
            if (host != null && host.startsWith("www.")) host = host.substring(4);
            return host;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void fetchOg(String link) {
        final int pos = bindPosition;
        final LinkPreviewViewHolder holder = this;
        LinkPreviewFetcher.fetch(link, p -> {
            // fetch() runs on a worker thread (and calls back inline for cached
            // previews), so every view touch has to hop to the UI thread.
            if (p == null) return;
            holder.itemView.post(() -> {
                if (holder.bindPosition != pos) return;
                if (holder.linkTitle != null && p.title != null && !p.title.isEmpty())
                    holder.linkTitle.setText(p.title);
                if (holder.linkDesc != null && p.description != null && !p.description.isEmpty()) {
                    holder.linkDesc.setVisibility(View.VISIBLE);
                    holder.linkDesc.setText(p.description);
                }
                if (holder.linkDomain != null && p.domain != null && !p.domain.isEmpty())
                    holder.linkDomain.setText(p.domain);
            });
            final String imageUrl = p.image;
            if (imageUrl != null && holder.linkImage != null) {
                LinkPreviewFetcher.loadImage(imageUrl, 640, bmp -> {
                    if (bmp == null) return;
                    holder.itemView.post(() -> {
                        if (holder.bindPosition != pos) return;
                        if (holder.wallMode) {
                            holder.linkImage.setMaxHeight((int) (220 * holder.itemView
                                    .getResources().getDisplayMetrics().density));
                        }
                        holder.linkImage.setImageBitmap(bmp);
                        // Deterministic height from the real aspect ratio:
                        // adjustViewBounds alone can measure against stale
                        // recycled bounds and collapse the photo to a strip.
                        // Cap tall images at the XML maxHeight (160dp).
                        int w = holder.linkImage.getWidth();
                        if (w > 0 && bmp.getWidth() > 0) {
                            LinearLayout.LayoutParams ilp =
                                    (LinearLayout.LayoutParams) holder.linkImage.getLayoutParams();
                            float d = holder.itemView.getResources().getDisplayMetrics().density;
                            int h = (int) (w * (float) bmp.getHeight() / bmp.getWidth());
                            int cap = (int) ((holder.wallMode ? 220 : 160) * d);
                            ilp.height = Math.max(1, Math.min(h, cap));
                            holder.linkImage.setLayoutParams(ilp);
                        }
                        holder.linkImage.setVisibility(View.VISIBLE);
                    });
                });
            }
        });
    }
}
