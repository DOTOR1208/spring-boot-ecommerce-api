package com.ecommerce.model;

public enum AuthRevocationOutboxStatus {
    PENDING,
    PROCESSING,
    PROCESSED,
    EXPIRED,
    DEAD
}
