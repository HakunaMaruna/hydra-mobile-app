package com.haligali.messenger.model;

/** A single chat message. */
public class Msg {
    public String id;
    public String peer;      // bare JID of the other party
    public boolean outgoing;
    public String text;      // decrypted, human-readable body
    public boolean encrypted;
    public long timestamp;
    public String imageUri; // local content:// / file:// / cached path
    /** Never left the device (no connection): waiting in the resend queue. */
    public static final int STATUS_QUEUED = -2;
    public int status; // -2=queued,0=sent,1=delivered,2=read,-1=failed

    // ---- media (photos, voice, video, audio, files) ----
    public String mediaUrl;       // remote URL (server stores ciphertext)
    public String mediaKey;       // base64 AES key for the remote blob
    public String mime;           // e.g. image/jpeg, audio/mp4
    public String fileName;       // original name
    public long durationMs;       // voice/video length
    public int mediaWidth;        // video/photo pixel width (0 = unknown)
    public int mediaHeight;       // video/photo pixel height (0 = unknown)
    public String waveform;       // comma-separated amplitudes 0..100
    public String mediaLocalPath; // decrypted local file (cache) once available
    public String mediaKind;      // "image" | "voice" | "video" | "audio" | "file"
    /** Sent without client-side recompression (original bytes kept). */
    public boolean original;

    // reply / forward / edit / delete
    public String replyToId;
    public String replyPreview;
    // Comment-to-comment quote inside a channel thread: replyToId stays the
    // post id (thread key for messagesForReply), the quoted comment lives here.
    public String quoteToId;
    public String quotePreview;
    public String forwardedFrom;
    public boolean edited;
    // channel post metadata (stage 3)
    public String author;        // signature author name (if enabled)
    public boolean silent;      // quiet post (no sound)
    public long expiresAt;      // auto-delete timestamp (0 = never)
    // ---- channel post content (stage 4) ----
    public java.util.List<String> albumMediaUrls;
    public java.util.List<String> albumMediaKeys;
    /** Local cached/decrypted files for album items, same indexes as urls. */
    public java.util.List<String> albumMediaLocals;
    public String pollQuestion;
    public java.util.List<String> pollOptions;
    public int pollCorrectIndex = -1;
    public java.util.List<String> buttonLabels;
    public java.util.List<String> buttonUrls;
    public boolean deletedForAll;

    // transient UI state (not persisted)
    public int uploadProgress = -1; // 0..100 while uploading, -1 = none
    public boolean uploading = false;
    /** Loaded from MAM history rather than delivered live: never counts as unread. */
    public boolean archived = false;
    /** True when {@link #timestamp} came from the server (MAM/offline delay), not the device clock. */
    public boolean authoritativeTimestamp = false;
    /** Local Instagram-style "like" reaction on this message. */
    public boolean liked = false;
    // ---- synced emoji reactions (HGREACT1) ----
    /** Per-sender reactions "key\u0001emoji;key\u0001emoji" (U+0001 between key and emoji). */
    public String reactionUsers;
    /** My own reaction emoji, "" when none. */
    public String myReaction = "";
    // ---- synced repost counter (HGREPOST1) ----
    /** ';'-joined dedupe keys "senderKey@targetPeer"; count = number of keys. */
    public String repostUsers;

    public Msg() {}

    public Msg(String peer, boolean outgoing, String text, boolean encrypted) {
        this.id = Long.toString(System.nanoTime());
        this.peer = peer;
        this.outgoing = outgoing;
        this.text = text;
        this.encrypted = encrypted;
        this.timestamp = System.currentTimeMillis();
    }

    /** True while the message waits for a connection to send it. */
    public boolean isQueued() {
        return outgoing && status == STATUS_QUEUED;
    }

    public boolean hasMedia() {
        return mediaKind != null || mediaUrl != null || mediaLocalPath != null || imageUri != null;
    }
}
