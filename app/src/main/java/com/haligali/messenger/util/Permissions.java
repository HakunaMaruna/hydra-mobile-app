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

    /** Only a role resolved for this room grants room permissions. */
    public static String roleOf(Context ctx, String peer, String roomRole) {
        if (roomRole != null && !roomRole.isEmpty()) {
            if (OWNER.equals(roomRole)) return OWNER;
            if (ADMIN.equals(roomRole)) return ADMIN;
            if (MODERATOR.equals(roomRole)) return MODERATOR;
        }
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

    public static boolean canInvite(String role) { return canDeleteOthers(role); }

    public static boolean canKick(String role) { return canDeleteOthers(role); }

    public static boolean canBan(String role) { return canWrite(role); }

    /** Unknown targets and equal/higher roles are never moderation targets. */
    public static boolean canModerateTarget(String actor, String target) {
        int targetRank = rank(target);
        return targetRank > 0 && rank(actor) > targetRank;
    }

    private static int rank(String role) {
        if (OWNER.equals(role)) return 4;
        if (ADMIN.equals(role)) return 3;
        if (MODERATOR.equals(role)) return 2;
        if (MEMBER.equals(role)) return 1;
        return 0;
    }

    public static boolean canChangeSettings(String role) { return OWNER.equals(role); }
}
