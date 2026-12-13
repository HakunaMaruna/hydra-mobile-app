package com.haligali.messenger.util;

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
    public enum Role { OWNER, ADMIN, SUBSCRIBER, UNKNOWN }

    private ChannelRoles() {}

    public static Role resolve(MultiUserChat muc, String ownBareJid) {
        if (muc == null || ownBareJid == null || ownBareJid.isEmpty()) return Role.UNKNOWN;
        try {
            if (contains(muc.getOwners(), ownBareJid)) return Role.OWNER;
        } catch (Throwable ignored) {}
        try {
            if (contains(muc.getAdmins(), ownBareJid)) return Role.ADMIN;
        } catch (Throwable ignored) {}
        try {
            if (contains(muc.getMembers(), ownBareJid)) return Role.SUBSCRIBER;
        } catch (Throwable ignored) {}
        // Affiliation lists may be forbidden for a plain member; the occupant
        // still carries our own affiliation from presence, which is
        // authoritative for self: owner/admin are managers, no affiliation
        // (or outcast) is a plain subscriber. Members fall through to the
        // role-based mapping below.
        try {
            for (EntityFullJid full : muc.getOccupants()) {
                if (!ownBareJid.equalsIgnoreCase(full.asBareJid().toString())) continue;
                Occupant me = muc.getOccupant(full);
                if (me == null) continue;
                org.jivesoftware.smackx.muc.MUCAffiliation aff = me.getAffiliation();
                if (aff == org.jivesoftware.smackx.muc.MUCAffiliation.owner) return Role.OWNER;
                if (aff == org.jivesoftware.smackx.muc.MUCAffiliation.admin) return Role.ADMIN;
                if (aff == org.jivesoftware.smackx.muc.MUCAffiliation.none
                        || aff == org.jivesoftware.smackx.muc.MUCAffiliation.outcast) return Role.SUBSCRIBER;
                MUCRole role = me.getRole();
                if (role == MUCRole.moderator || role == MUCRole.participant) return Role.ADMIN;
                if (role == MUCRole.visitor) return Role.SUBSCRIBER;
            }
        } catch (Throwable ignored) {}
        return Role.UNKNOWN;
    }

    /** Owner or admin: may publish posts. */
    public static boolean canPublish(Role role) {
        return role == Role.OWNER || role == Role.ADMIN;
    }

    /**
     * True when this account is banned (outcast affiliation) in the room.
     * Presence carries our own affiliation, so this also works when the
     * outcast list itself is forbidden for plain members.
     */
    public static boolean isOutcast(MultiUserChat muc, String ownBareJid) {
        if (muc == null || ownBareJid == null || ownBareJid.isEmpty()) return false;
        try {
            if (contains(muc.getOutcasts(), ownBareJid)) return true;
        } catch (Throwable ignored) {}
        try {
            for (EntityFullJid full : muc.getOccupants()) {
                if (!ownBareJid.equalsIgnoreCase(full.asBareJid().toString())) continue;
                Occupant me = muc.getOccupant(full);
                if (me != null && me.getAffiliation() == org.jivesoftware.smackx.muc.MUCAffiliation.outcast) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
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
