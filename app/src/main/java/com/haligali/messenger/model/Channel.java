package com.haligali.messenger.model;

/** Channel entity; backed by an XMPP MUC room, optional OMEMO per room config. */
public class Channel {
    public enum Visibility { PUBLIC, PRIVATE }
    public enum Role { OWNER, ADMIN, SUBSCRIBER }
    public enum Encryption { PLAIN, OMEMO }

    public String jid;              // room@conference.localhost
    public String name;
    public String description;
    /** Discovery tags (canonical, without '#'); server copy lives on the panel. */
    public java.util.List<String> tags = new java.util.ArrayList<>();
    public String avatarUri;
    public String username;         // public username / localpart
    public String inviteLink;       // generated per-channel invite (invite token, not trusted client-side)
    public boolean inviteOnly;      // private/public+invite
    public Visibility visibility = Visibility.PUBLIC;
    public Encryption encryption = Encryption.PLAIN;
    public boolean commentsEnabled = false;
    public boolean viewsEnabled = true;
    public boolean notificationsMuted = false;
    public int subscriberCount;
    public long createdAt;
    public long lastActivity;
    public String lastPreview;

    public Role myRole = Role.SUBSCRIBER;
    public boolean subscribed;

    public boolean canPublish() { return myRole == Role.OWNER || myRole == Role.ADMIN; }
    public boolean isAdmin() { return canPublish(); }
    public boolean isOwner() { return myRole == Role.OWNER; }
}
