package com.ecommerce.eda;

/**
 * Canonical RabbitMQ routing keys and event types for domain and saga events.
 */
public final class EdaRoutingKeys {

    public static final String SCHEMA_VERSION_V1 = "v1";

    public static final String ORDER_COMPLETED_ROUTING_KEY = "order.event.completed";
    public static final String ORDER_COMPLETED_EVENT_TYPE = "OrderCompletedEvent";

    public static final String HEADER_EVENT_TYPE = "x-event-type";
    public static final String HEADER_SCHEMA_VERSION = "x-schema-version";
    public static final String HEADER_CORRELATION_ID = "x-correlation-id";
    public static final String HEADER_RETRY_COUNT = "x-retry-count";
    public static final String HEADER_LAST_ERROR = "x-last-error";

    public static final String MDC_CORRELATION_ID = "correlationId";
    public static final String MDC_EVENT_ID = "eventId";

    private EdaRoutingKeys() {
    }
}
