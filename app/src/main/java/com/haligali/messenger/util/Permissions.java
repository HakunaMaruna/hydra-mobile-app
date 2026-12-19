package com.haligali.messenger.util;

import android.content.Context;

/**
 * Small role matrix for rooms: owner, admin, moderator, member.
 * Rights stay deliberately simple; the server still enforces its own rules.
 */
public final class Permissions {

    public static final String OWNER = "OWNER";
    public static final String ADMIN = "ADMIN";
    public static final String MODERATOR = "MODERATOR";
    public static final String MEMBER = "MEMBER";

    private Permissions() {}

    /** Room affiliation wins; the panel moderator role is the fallback. */
    public static String roleOf(Context ctx, String peer, String roomRole) {
        if (roomRole != null && !roomRole.isEmpty()) {
            if (OWNER.equals(roomRole)) return OWNER;
            if (ADMIN.equals(roomRole)) return ADMIN;
        }
        if (ctx != null && peer != null && RoleStore.isModerator(ctx, peer)) return MODERATOR;
        return MEMBER;
    }

    public static String fromRoomRole(String roomRole) {
        return roleOf(null, null, roomRole);
    }

    public static boolean canWrite(String role) { return OWNER.equals(role) || ADMIN.equals(role); }

    public static boolean canDeleteOthers(String role) {
        return OWNER.equals(role) || ADMIN.equals(role) || MODERATOR.equals(role);
    }

    public static boolean canPin(String role) { return canDeleteOthers(role); }

    public static boolean canInvite(String role) { return OWNER.equals(role) || ADMIN.equals(role); }

    public static boolean canChangeSettings(String role) { return OWNER.equals(role); }
}
