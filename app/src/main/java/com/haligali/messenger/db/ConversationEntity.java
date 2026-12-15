package com.haligali.messenger.db;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

@Entity(tableName = "conversations")
public class ConversationEntity {
    @PrimaryKey @NonNull
    public String peer = "";
    public String title = "";
    public String type = "DIRECT"; // ChatType name
    public String lastMessage = "";
    public long lastTimestamp;
    public boolean encrypted;
    public boolean isShop;
    public int unread;
    public boolean mention;
    public int mentionCount;
    public boolean pinned;
    public boolean muted;
}
