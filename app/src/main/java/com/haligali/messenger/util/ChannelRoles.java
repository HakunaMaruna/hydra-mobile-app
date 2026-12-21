package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.jxmpp.jid.EntityFullJid;
import org.jivesoftware.smackx.muc.Affiliate;
import org.jivesoftware.smackx.muc.MUCRole;
import org.jivesoftware.smackx.muc.MultiUserChat;
import org.jivesoftware.smackx.muc.Occupant;

import java.util.List;

/**
 * Viewer role inside a channel (MUC room), read from XEP-0045 affiliations.
 *
 * Channels are one-way: the owner and admins publish, subscribers only read.
 * The room itself enforces this (moderated + members-only); this helper only
 * decides what the client shows, and must never be treated as the authority.
 */
public final class ChannelRoles {
    public enum Role { OWNER, ADMIN, MODERATOR, SUBSCRIBER, UNKNOWN }

    private ChannelRoles() {}

    /**
     * Own occupant entry in the room, or null when not (yet) listed.
     * Occupants are keyed by their room JID (room@conference/nick), so
     * {@code full.asBareJid()} is ALWAYS the room bare JID — comparing it
     * with our own bare JID never matches (that was the bug: every
     * role/type check silently saw "not joined"). Match instead by the
     * real JID exposed on the occupant when the server reveals it, and
     * otherwise by the current nickname reported by the joined room.
     */
    @Nullable public static Occupant ownOccupant(@Nullable MultiUserChat muc, @Nullable String ownBareJid) {
        if (muc == null || ownBareJid == null || ownBareJid.isEmpty()) return null;
        try {
            for (EntityFullJid full : muc.getOccupants()) {
                Occupant occ = muc.getOccupant(full);
                if (occ == null) continue;
                boolean sameUser = false;
                try {
                    org.jxmpp.jid.Jid real = occ.getJid();
                    if (real != null && real.asBareJid() != null
                            && ownBareJid.equalsIgnoreCase(real.asBareJid().toString())) {
                        sameUser = true;
                    }
                } catch (Throwable ignored) {}
                if (!sameUser && occ.getJid() == null) {
                    try {
                        if (full.getResourcepart() != null
                                && full.getResourcepart().equals(muc.getNickname())) {
                            sameUser = true;
                        }
                    } catch (Throwable ignored) {}
                }
                if (sameUser) return occ;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @NonNull public static Role resolve(@Nullable MultiUserChat muc, @Nullable String ownBareJid) {
        if (muc == null || ownBareJid == null || ownBareJid.isEmpty()) return Role.UNKNOWN;
        // Own presence works even when affiliation lists are forbidden. Check
        // the occupant role before member affiliation so moderators stay distinct.
        try {
            Occupant me = ownOccupant(muc, ownBareJid);
            if (me != null) {
                org.jivesoftware.smackx.muc.MUCAffiliation aff = me.getAffiliation();
                if (aff == org.jivesoftware.smackx.muc.MUCAffiliation.owner) return Role.OWNER;
                if (aff == org.jivesoftware.smackx.muc.MUCAffiliation.admin) return Role.ADMIN;
                if (aff == org.jivesoftware.smackx.muc.MUCAffiliation.outcast) return Role.SUBSCRIBER;
                MUCRole role = me.getRole();
                if (role == MUCRole.moderator) return Role.MODERATOR;
                return Role.SUBSCRIBER;
            }
        } catch (Throwable ignored) {}
        try { if (contains(muc.getOwners(), ownBareJid)) return Role.OWNER; } catch (Throwable ignored) {}
        try { if (contains(muc.getAdmins(), ownBareJid)) return Role.ADMIN; } catch (Throwable ignored) {}
        try { if (contains(muc.getMembers(), ownBareJid)) return Role.SUBSCRIBER; } catch (Throwable ignored) {}
        return Role.UNKNOWN;
    }

    /** Owner or admin: may publish posts. */
    public static boolean canPublish(@NonNull Role role) {
        return role == Role.OWNER || role == Role.ADMIN;
    }

    /**
     * True when this account is banned (outcast affiliation) in the room.
     * Presence carries our own affiliation, so this also works when the
     * outcast list itself is forbidden for plain members.
     */
    public static boolean isOutcast(@Nullable MultiUserChat muc, @Nullable String ownBareJid) {
        if (muc == null || ownBareJid == null || ownBareJid.isEmpty()) return false;
        try {
            if (contains(muc.getOutcasts(), ownBareJid)) return true;
        } catch (Throwable ignored) {}
        try {
            Occupant me = ownOccupant(muc, ownBareJid);
            if (me != null && me.getAffiliation() == org.jivesoftware.smackx.muc.MUCAffiliation.outcast) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Affiliation of the account in the room, or null when unknown. */
    @Nullable public static String affiliationOf(@Nullable MultiUserChat muc, @Nullable String bareJid) {
        if (muc == null || bareJid == null || bareJid.isEmpty()) return null;
        try {
            for (EntityFullJid full : muc.getOccupants()) {
                Occupant occupant = muc.getOccupant(full);
                if (occupant != null && occupant.getJid() != null
                        && bareJid.equalsIgnoreCase(occupant.getJid().asBareJid().toString())
                        && occupant.getAffiliation() != null) {
                    return occupant.getAffiliation().name();
                }
            }
        } catch (Throwable ignored) {}
        try {
            boolean owner = contains(muc.getOwners(), bareJid);
            if (owner) return "owner";
            boolean admin = contains(muc.getAdmins(), bareJid);
            if (admin) return "admin";
            boolean member = contains(muc.getMembers(), bareJid);
            if (member) return "member";
            if (contains(muc.getOutcasts(), bareJid)) return "outcast";
            return "none";
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean contains(List<Affiliate> list, String ownBareJid) {
        if (list == null) return false;
        for (Affiliate a : list) {
            try {
                if (a.getJid() != null
                        && ownBareJid.equalsIgnoreCase(a.getJid().asBareJid().toString())) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }
}
