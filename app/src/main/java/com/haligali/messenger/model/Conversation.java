package com.haligali.messenger.model;

/** A conversation row in the chat list. */
public class Conversation {
    public String peer;          // bare JID
    public String title;         // display name
    public String lastMessage;   // preview
    public long lastTimestamp;
    public boolean encrypted;
    public boolean isShop;
    public ChatType type;          // DIRECT / GROUP / CHANNEL / SHOP

    public Conversation(String peer, String title, String lastMessage, long lastTimestamp, boolean encrypted, boolean isShop) {
        this(peer, title, lastMessage, lastTimestamp, encrypted, isShop, isShop ? ChatType.SHOP : ChatType.DIRECT);
    }

    public Conversation(String peer, String title, String lastMessage, long lastTimestamp, boolean encrypted, boolean isShop, ChatType type) {
        this.peer = peer;
        this.title = title;
        this.lastMessage = lastMessage;
        this.lastTimestamp = lastTimestamp;
        this.encrypted = encrypted;
        this.isShop = isShop;
        this.type = type != null ? type : (isShop ? ChatType.SHOP : ChatType.DIRECT);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Conversation)) return false;
        Conversation c = (Conversation) o;
        return lastTimestamp == c.lastTimestamp
                && encrypted == c.encrypted
                && isShop == c.isShop
                && java.util.Objects.equals(peer, c.peer)
                && java.util.Objects.equals(title, c.title)
                && java.util.Objects.equals(lastMessage, c.lastMessage)
                && type == c.type;
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(peer, title, lastMessage, lastTimestamp, encrypted, isShop, type);
    }
}
