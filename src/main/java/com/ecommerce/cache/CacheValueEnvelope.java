package com.ecommerce.cache;

import java.util.Optional;

/**
 * Compact string envelope for cache Redis values:
 * <ul>
 *     <li>{@code V:<payload>} — cached positive value (typed JSON or integer stock)</li>
 *     <li>{@code N:} — negative-cache sentinel indicating a nonexistent or deleted product</li>
 * </ul>
 * Distinguishing {@code N:} before JSON deserialization prevents type conflicts on shared metadata keys.
 */
public final class CacheValueEnvelope {

    public static final String VALUE_PREFIX = "V:";
    public static final String NEGATIVE_SENTINEL = "N:";

    public enum LookupStatus {
        HIT,
        NEGATIVE_HIT,
        MISS
    }

    private CacheValueEnvelope() {
    }

    public static String encodeValue(final String payload) {
        return VALUE_PREFIX + payload;
    }

    public static String encodeStock(final int stock) {
        return VALUE_PREFIX + stock;
    }

    public static boolean isNegative(final String raw) {
        return NEGATIVE_SENTINEL.equals(raw);
    }

    public static boolean isValue(final String raw) {
        return raw != null && raw.startsWith(VALUE_PREFIX);
    }

    public static String extractPayload(final String raw) {
        if (!isValue(raw)) {
            throw new IllegalArgumentException("Raw cache entry does not have value prefix");
        }
        return raw.substring(VALUE_PREFIX.length());
    }

    public static Optional<Integer> parseStock(final String raw) {
        if (!isValue(raw)) {
            return Optional.empty();
        }
        try {
            int parsed = Integer.parseInt(raw.substring(VALUE_PREFIX.length()));
            return parsed >= 0 ? Optional.of(parsed) : Optional.empty();
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }
}
