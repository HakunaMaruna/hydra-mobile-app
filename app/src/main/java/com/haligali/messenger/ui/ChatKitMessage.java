package com.haligali.messenger.ui;

import com.stfalcon.chatkit.commons.models.IMessage;
import com.stfalcon.chatkit.commons.models.IUser;
import com.stfalcon.chatkit.commons.models.MessageContentType;

import java.util.Date;

/** ChatKit {@link IMessage} backed by our {@link com.haligali.messenger.model.Msg}. */
public class ChatKitMessage implements IMessage, MessageContentType.Image {
    private final String id;
    private final String text;
    private final IUser user;
    private final Date createdAt;
    private final String imageUrl;
    private final int status;

    public ChatKitMessage(String id, String text, IUser user, Date createdAt) {
        this(id, text, user, createdAt, null);
    }

    public ChatKitMessage(String id, String text, IUser user, Date createdAt, String imageUrl) {
        this(id, text, user, createdAt, imageUrl, -1);
    }

    public ChatKitMessage(String id, String text, IUser user, Date createdAt, String imageUrl, int status) {
        this.id = id;
        this.text = text;
        this.user = user;
        this.createdAt = createdAt;
        this.imageUrl = imageUrl;
        this.status = status;
    }

    @Override public String getId() { return id; }
    @Override public String getText() {
        if (imageUrl != null) return null;
        String base = text == null ? "" : text;
        if (status == com.haligali.messenger.model.Msg.STATUS_QUEUED) return base + "  \uD83D\uDD53";
        if (status == 0) return base + "  \u2713";
        if (status >= 1) return base + "  \u2713\u2713";
        return base;
    }
    @Override public IUser getUser() { return user; }
    @Override public Date getCreatedAt() { return createdAt; }
    @Override public String getImageUrl() { return imageUrl; }
}
