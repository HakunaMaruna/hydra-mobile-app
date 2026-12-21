package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the device ids out of Smack's OMEMO failure text.
 *
 * <p>Smack reports most decryption problems as {@code CryptoFailedException}
 * with the same sentence ("Transported key could not be decrypted, since no
 * suitable message key was provided") followed by the ids of every recipient
 * key in the stanza header. Two important consequences:</p>
 *
 * <ul>
 *   <li>The list is <b>every key in the header</b>, not the keys that were
 *       tried. It therefore cannot be used to decide whether our own device was
 *       addressed; a stanza that failed because its single-use message key was
 *       already consumed still lists our id.</li>
 *   <li>The sentence itself is not evidence of a missing key. A missing key, a
 *       consumed key, a broken ratchet and an untrusted identity all produce
 *       it, so diagnostics must never be built on the text alone.</li>
 * </ul>
 *
 * <p>What the text can do reliably is answer "how many devices was this
 * message addressed to, and which ones" &mdash; useful context when a message
 * cannot be read and the sender's device list has to be inspected.</p>
 *
 * <p>Pure string logic (no Android, no Smack) so it is unit-testable.</p>
 */
public final class OmemoDiag {

    private static final Pattern PROVIDED_KEYS =
            Pattern.compile("Provides keys:\\s*\\[([^\\]]*)]");

    private OmemoDiag() {}

    /**
     * Device ids named in the stanza header, as parsed from the Smack exception
     * text. Empty when the message carries no such list (an auth-tag or payload
     * failure, which Smack reports without a recipient listing).
     */
    @NonNull public static Set<Integer> providedDeviceIds(@Nullable String message) {
        if (message == null || message.isEmpty()) return Collections.emptySet();
        Matcher m = PROVIDED_KEYS.matcher(message);
        if (!m.find()) return Collections.emptySet();
        Set<Integer> ids = new LinkedHashSet<>();
        for (String part : m.group(1).split(",")) {
            String trimmed = part.trim();
            if (trimmed.isEmpty()) continue;
            try {
                ids.add(Integer.parseInt(trimmed));
            } catch (NumberFormatException ignored) {
                // A malformed entry must not discard the ids we did parse.
            }
        }
        return ids;
    }

    /**
     * True when the text lists the given device as a recipient.
     *
     * <p>This only means the sender addressed that device; it says nothing about
     * why decryption failed, and a failed stanza that was already decrypted once
     * also answers true.</p>
     */
    public static boolean addressedTo(@NonNull String message, int deviceId) {
        return providedDeviceIds(message).contains(deviceId);
    }

    /**
     * Short, log-friendly summary of a failed decryption attempt.
     *
     * <p>Deliberately describes the header ("addressed to N devices, ours
     * present/absent") instead of guessing a cause, because the same Smack text
     * covers several causes that need different fixes.</p>
     */
    @NonNull public static String describe(@NonNull String message, int ownDeviceId) {
        Set<Integer> ids = providedDeviceIds(message);
        if (ids.isEmpty()) return "no-recipient-list";
        String own = ids.contains(ownDeviceId)
                ? "ours-present" : "ours-absent-" + ownDeviceId;
        return "recipients=" + ids.size() + " " + own;
    }
}
