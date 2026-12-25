package com.ecommerce.model;

public enum AuthProjectionStateStatus {
    UNINITIALIZED(0),
    REBUILDING(1),
    CUTTING_OVER(2),
    READY(3),
    DEGRADED(4);

    private final int code;

    AuthProjectionStateStatus(final int code) {
        this.code = code;
    }

    public int getCode() {
        return this.code;
    }
}
