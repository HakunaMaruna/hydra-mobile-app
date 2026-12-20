package com.haligali.messenger.util;

/**
 * Registry of deep-link schemes used by Hydra. Legacy haligali:// links are still accepted.
 *
 * <p>When adding a new deep link, document it here AND in {@code DEEPLINKS.md}
 * at the project root, and add a constant below.
 */
public final class DeepLinks {
    private DeepLinks() {}

    /** Scheme used by all in-app deep links. */
    public static final String SCHEME = "hydra";

    /** Sticker pack install link: {@code hydra://stickerpack?d=<base64-json>}. */
    public static final String STICKER_PACK_HOST = "stickerpack";
    public static final String STICKER_PACK = SCHEME + "://" + STICKER_PACK_HOST;

    /** Sticker pack by name: {@code hydra://sticker/<name>}. */
    public static final String STICKER_HOST = "sticker";

    /** Mini App: {@code hydra://app/<app_id>}. */
    public static final String APP_HOST = "app";

    /** Emoji pack: {@code hydra://emoji/<pack_name>}. */
    public static final String EMOJI_HOST = "emoji";

    /** Shared space: {@code hydra://my_space/<slug>[?t=<private-invite-token>]}. */
    public static final String MY_SPACE_HOST = "my_space";

    /** Legacy scheme kept for backward compatibility with old links. */
    public static final String LEGACY_SCHEME = "haligali";
}
