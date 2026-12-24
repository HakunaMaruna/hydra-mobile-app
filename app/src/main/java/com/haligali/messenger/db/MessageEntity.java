package com.haligali.messenger.db;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

@Entity(tableName = "messages", indices = {
        @Index(value = {"peer", "timestamp"}),
        @Index(value = {"peer"})
})
public class MessageEntity {
    @PrimaryKey @NonNull
    public String id = "";
    public String peer = "";      // bare JID
    public boolean outgoing;
    public String text = "";
    public boolean encrypted;
    public long timestamp;
    public String imageUri;       // local uri
    public int status;            // 0=sent,1=delivered,2=read
    public boolean edited;
    public boolean deletedForAll;
    public String replyToId;
    public String replyPreview;
    public String quoteToId;
    public String quotePreview;
    public String forwardedFrom;

    // media
    public String mediaUrl;
    public String mediaKey;
    public String mime;
    public String fileName;
    public long durationMs;
    public int mediaWidth;
    public int mediaHeight;
    public String waveform;
    public String mediaLocalPath;
    public String mediaKind;
    public String albumUrls;  // JSON array of remote urls
    public String albumKeys;  // JSON array of base64 keys
    public String albumLocals; // JSON array of local cached paths
    // synced reactions / reposts (v5)
    public String reactionUsers;
    public String repostUsers;
    public String myReaction;
    // stage 3 channel post metadata
    public String author;
    public boolean silent;
    public long expiresAt;
}
