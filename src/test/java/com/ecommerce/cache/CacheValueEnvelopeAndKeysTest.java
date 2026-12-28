package com.ecommerce.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ProductCacheKeys & CacheValueEnvelope Unit Tests")
class CacheValueEnvelopeAndKeysTest {

    @Test
    @DisplayName("Keys should include v1 schema version and matching {id} Redis Cluster hash-tag")
    void productCacheKeys_ShouldIncludeSchemaVersionAndClusterHashTag() {
        assertEquals("cache:product:v1:{42}:meta", ProductCacheKeys.metaKey(42));
        assertEquals("cache:product:v1:{42}:stock", ProductCacheKeys.stockKey(42));
        assertEquals("product:v1:42", ProductCacheKeys.singleFlightKey(42));
        assertEquals(
                List.of("cache:product:v1:{42}:meta", "cache:product:v1:{42}:stock"),
                ProductCacheKeys.productKeys(42)
        );
    }

    @Test
    @DisplayName("Envelope should encode/decode positive values and negative sentinel cleanly without collision")
    void envelope_EncodeDecode_DistinguishesValueAndNegativeSentinel() {
        String encodedJson = CacheValueEnvelope.encodeValue("{\"id\":1}");
        assertTrue(CacheValueEnvelope.isValue(encodedJson));
        assertFalse(CacheValueEnvelope.isNegative(encodedJson));
        assertEquals("{\"id\":1}", CacheValueEnvelope.extractPayload(encodedJson));

        assertTrue(CacheValueEnvelope.isNegative(CacheValueEnvelope.NEGATIVE_SENTINEL));
        assertFalse(CacheValueEnvelope.isValue(CacheValueEnvelope.NEGATIVE_SENTINEL));
        assertThrows(IllegalArgumentException.class,
                () -> CacheValueEnvelope.extractPayload(CacheValueEnvelope.NEGATIVE_SENTINEL));
    }

    @Test
    @DisplayName("Stock parser should accept non-negative integers and treat corrupted/negative values as MISS")
    void parseStock_ValidAndCorruptedEntries() {
        assertEquals(Optional.of(0), CacheValueEnvelope.parseStock(CacheValueEnvelope.encodeStock(0)));
        assertEquals(Optional.of(42), CacheValueEnvelope.parseStock(CacheValueEnvelope.encodeStock(42)));
        assertEquals(Optional.empty(), CacheValueEnvelope.parseStock("V:-5"));
        assertEquals(Optional.empty(), CacheValueEnvelope.parseStock("V:abc"));
        assertEquals(Optional.empty(), CacheValueEnvelope.parseStock("42"));
        assertEquals(Optional.empty(), CacheValueEnvelope.parseStock(CacheValueEnvelope.NEGATIVE_SENTINEL));
        assertEquals(Optional.empty(), CacheValueEnvelope.parseStock(null));
    }
}
