package com.ecommerce.service;

public enum ProjectionAuthDecision {
    ALLOWED,
    REVOKED,
    DEGRADED_CHECK_DB,
    UNAVAILABLE_503
}
