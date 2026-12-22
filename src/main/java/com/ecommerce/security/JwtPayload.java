package com.ecommerce.security;

import java.util.Date;

public record JwtPayload(
        String jti,
        Integer userId,
        String username,
        String familyId,
        Date issuedAt,
        long tokenVersion,
        Date expiration
) {
    public boolean isExpired() {
        return this.expiration == null || this.expiration.before(new Date());
    }

    public long getRemainingExpirationMillis() {
        if (this.expiration == null) {
            return 0L;
        }
        return Math.max(0L, this.expiration.getTime() - System.currentTimeMillis());
    }
}
