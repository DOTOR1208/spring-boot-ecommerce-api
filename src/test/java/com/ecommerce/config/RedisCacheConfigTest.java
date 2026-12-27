package com.ecommerce.config;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

@DisplayName("RedisCacheConfig Unit Tests")
class RedisCacheConfigTest {

    private final RedisCacheConfig config = new RedisCacheConfig();

    @Test
    @DisplayName("redisConnectionFactory should configure explicit 2000ms cache command timeout")
    void redisConnectionFactory_ConfiguresExplicitCommandTimeout() {
        LettuceConnectionFactory factory = config.redisConnectionFactory("localhost", 6379, Duration.ofMillis(2000L));
        assertEquals(Duration.ofMillis(2000L), factory.getClientConfiguration().getCommandTimeout());
    }

    @Test
    @DisplayName("authRedisConnectionFactory should configure tight 1500ms command timeout instead of 60s default")
    void authRedisConnectionFactory_ConfiguresExplicitCommandTimeout() {
        LettuceConnectionFactory factory = config.authRedisConnectionFactory("localhost", 6379, 1500L);
        assertEquals(Duration.ofMillis(1500L), factory.getClientConfiguration().getCommandTimeout());
    }
}
