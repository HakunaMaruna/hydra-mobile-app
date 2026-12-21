package com.haligali.messenger.ui;

import androidx.annotation.NonNull;

import com.haligali.messenger.model.Msg;

/**
 * Reply/edit thread state extracted from {@link ChatKitChatActivity} as part of
 * remediation {@code 2.1.3.c}.
 * <p>
 * Owns the pending reply/edit targets and orchestrates the reply bar and the
 * editor. UI concerns (bar visibility/text, input filling, list scrolling)
 * are reported back through {@link Ui}, so this class has no direct dependency
 * on Android views and stays testable.
 */
public class ThreadManager {
    /** UI callbacks implemented by the activity. */
    public interface Ui {
        /** Reflect the current edit/reply target in the reply bar. */
        void renderReplyBar(Msg editingMsg, Msg replyTarget);

        /** Open the editor for {@code msg} (fill input, focus, keyboard). */
        void startEditing(Msg msg);

        /** Scroll the list to {@code msgId} and pulse it. */
        void jumpToMessage(String msgId);

        /** Whether the conversation is near the bottom. */
        boolean isNearBottom();

        /** Keep the chat scrolled after the reply bar changed. */
        void keepBottomAfterBar(boolean nearBottom);
    }

    private final Ui ui;
    private Msg replyTarget;
    private Msg editingMsg;

    public ThreadManager(Ui ui) {
        this.ui = ui;
    }

    /** Currently quoted message, or {@code null}. */
    @NonNull public Msg replyTarget() {
        return replyTarget;
    }

    /** Currently edited message, or {@code null}. */
    @NonNull public Msg editingMsg() {
        return editingMsg;
    }

    /** Whether the input is in edit mode. */
    public boolean isEditing() {
        return editingMsg != null;
    }

    /** Start replying to {@code msg} (and leave edit mode). */
    public void setReply(@NonNull Msg msg) {
        editingMsg = null;
        replyTarget = msg;
        ui.renderReplyBar(null, msg);
        ui.keepBottomAfterBar(ui.isNearBottom());
    }

    /** Close any reply and hide the reply bar. */
    public void clearReply() {
        replyTarget = null;
        ui.renderReplyBar(null, null);
    }

    /** Start editing {@code msg} (and leave reply mode). */
    public void startEdit(@NonNull Msg msg) {
        editingMsg = msg;
        replyTarget = null;
        ui.renderReplyBar(msg, null);
        ui.startEditing(msg);
        ui.keepBottomAfterBar(ui.isNearBottom());
    }

    /** Close both edit and reply (cancel / after successful edit send). */
    public void clearEditing() {
        editingMsg = null;
        replyTarget = null;
        ui.renderReplyBar(null, null);
    }

    /** Scroll the list to {@code msgId} and pulse it. */
    public void jumpToMessage(@NonNull String msgId) {
        ui.jumpToMessage(msgId);
    }
}