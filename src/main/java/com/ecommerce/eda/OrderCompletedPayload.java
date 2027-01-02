package com.ecommerce.eda;

import java.time.Instant;

/**
 * Payload emitted when an order reaches COMPLETED state.
 */
public record OrderCompletedPayload(
        Integer orderId,
        Integer userId,
        String username,
        int itemCount,
        double totalAmount,
        Instant completedAt) {
}
