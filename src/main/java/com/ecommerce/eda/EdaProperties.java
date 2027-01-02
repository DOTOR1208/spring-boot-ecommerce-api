package com.ecommerce.eda;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.eda")
public class EdaProperties {

    private boolean outboxPollerEnabled = true;

    private long outboxPollDelayMs = 2_000L;

    private int outboxBatchSize = 50;

    private long outboxLeaseDurationMs = 30_000L;

    private int outboxMaxRetries = 10;

    private long outboxBackoffBaseMs = 2_000L;

    private long outboxBackoffMaxMs = 60_000L;

    private long publishConfirmTimeoutMs = 5_000L;

    private int consumerMaxRetries = 3;

    private long consumerRetryDelayMs = 3_000L;
}
