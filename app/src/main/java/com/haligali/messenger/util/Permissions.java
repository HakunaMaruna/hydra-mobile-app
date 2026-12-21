package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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
    @NonNull public static String roleOf(@NonNull Context ctx, @NonNull String peer, @Nullable String roomRole) {
        if (roomRole != null && !roomRole.isEmpty()) {
            if (OWNER.equals(roomRole)) return OWNER;
            if (ADMIN.equals(roomRole)) return ADMIN;
            if (MODERATOR.equals(roomRole)) return MODERATOR;
        }
        return MEMBER;
    }

    @NonNull public static String fromRoomRole(@NonNull String roomRole) {
        return roleOf(null, null, roomRole);
    }

    public static boolean canWrite(@NonNull String role) { return OWNER.equals(role) || ADMIN.equals(role); }

    public static boolean canDeleteOthers(@NonNull String role) {
        return OWNER.equals(role) || ADMIN.equals(role) || MODERATOR.equals(role);
    }

    public static boolean canPin(@NonNull String role) { return canDeleteOthers(role); }

    public static boolean canInvite(@NonNull String role) { return canDeleteOthers(role); }

    public static boolean canKick(@NonNull String role) { return canDeleteOthers(role); }

    public static boolean canBan(@NonNull String role) { return canWrite(role); }

    /** Unknown targets and equal/higher roles are never moderation targets. */
    public static boolean canModerateTarget(@NonNull String actor, @NonNull String target) {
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

    public static boolean canChangeSettings(@NonNull String role) { return OWNER.equals(role); }
}
