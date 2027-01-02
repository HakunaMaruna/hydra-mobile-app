package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.XmppManager;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.DiagLog;

/**
 * Reaction (like) logic extracted from {@link ChatKitChatActivity} as part of
 * remediation {@code 2.1.3.b}.
 * <p>
 * Encapsulates the reaction toggle cycle and the XMPR {@code setMyReaction}
 * call. UI concerns (heart burst, adapter refresh, haptics) stay in the
 * activity and are reported back through {@link Callback}, so this class has
 * no direct dependency on Android views.
 */
public class ReactionManager {
    /** The single reaction emoji used by the like toggle. */
    public static final String REACTION_HEART = "\u2764\uFE0F";

    /** Reported back to the activity so it can update the UI. */
    public interface Callback {
        /** Called after the local optimistic state is applied. {@code liked} is
         *  the new reaction state. */
        void onReactionToggled(Msg msg, boolean liked);
        /** Called when the XMPR request failed so the activity can keep/show
         *  the optimistic state and surface the error. */
        void onReactionFailed(Msg msg, Throwable t);
    }

    private final XmppManager xmpp;
    private final Callback cb;
    private final android.content.Context appCtx;

    public ReactionManager(XmppManager xmpp, android.content.Context ctx, Callback cb) {
        this.xmpp = xmpp;
        this.cb = cb;
        this.appCtx = ctx == null ? null : ctx.getApplicationContext();
    }

    /** Toggle the quick reaction on {@code msg} (chosen emoji <-> none). */
    public boolean toggleLike(@Nullable Msg msg) {
        if (msg == null || msg.id == null) return false;
        String quick = appCtx == null
                ? REACTION_HEART
                : com.haligali.messenger.util.ReactionPrefs.getQuickReaction(appCtx);
        String cur = msg.myReaction == null ? "" : msg.myReaction;
        boolean liked = !quick.equals(cur);
        String neu = liked ? quick : "";
        applyReaction(msg, neu);
        return liked;
    }

    /** Set a specific reaction on {@code msg}. */
    public void setReaction(@Nullable Msg msg, @NonNull String emoji) {
        if (msg == null || msg.id == null) return;
        applyReaction(msg, emoji);
    }

    private void applyReaction(Msg msg, String neu) {
        String cur = msg.myReaction == null ? "" : msg.myReaction;
        boolean liked = !neu.isEmpty();
        // Optimistic update: the Msg instance is shared with the adapter so
        // DiffUtil would not notice without an explicit refresh (handled by
        // the activity via Callback.onReactionToggled).
        msg.myReaction = neu;
        msg.liked = REACTION_HEART.equals(neu);
        try {
            xmpp.setMyReaction(msg.peer, msg.id, neu);
        } catch (Throwable t) {
            // Keep the optimistic state; the activity decides whether to roll
            // it back or surface the error.
            if (cb != null) cb.onReactionFailed(msg, t);
            DiagLog.w("REACTION", "setMyReaction failed id=" + msg.id + ": " + t);
        }
        if (cb != null) cb.onReactionToggled(msg, liked);
    }
}
