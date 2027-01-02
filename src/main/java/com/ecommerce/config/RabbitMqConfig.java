package com.ecommerce.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Declares the durable RabbitMQ topology for domain events, non-blocking TTL retry, and DLX/DLQ.
 *
 * <ul>
 *     <li>{@code ecommerce.events} (TopicExchange): primary entry point for all domain events and saga commands.</li>
 *     <li>{@code ecommerce.retry} (TopicExchange) -&gt; {@code q.retry.delay}: holds transient failures with per-message
 *         TTL and dead-letters back into {@code ecommerce.events} while preserving the original routing key.</li>
 *     <li>{@code ecommerce.dlx} (TopicExchange) -&gt; {@code q.ecommerce.dlq}: terminal dead-letter store for poison
 *         pills and retry-exhausted messages, preserving original routing keys and {@code x-death} metadata.</li>
 * </ul>
 */
@Configuration
public class RabbitMqConfig {

    public static final String MAIN_EXCHANGE = "ecommerce.events";
    public static final String RETRY_EXCHANGE = "ecommerce.retry";
    public static final String DLX_EXCHANGE = "ecommerce.dlx";

    public static final String ORDER_NOTIFICATIONS_QUEUE = "q.order.notifications";
    public static final String RETRY_DELAY_QUEUE = "q.retry.delay";
    public static final String DLQ_QUEUE = "q.ecommerce.dlq";

    public static final String ORDER_EVENT_BINDING_PATTERN = "order.event.#";

    @Bean
    public TopicExchange mainEventsExchange() {
        return new TopicExchange(MAIN_EXCHANGE, true, false);
    }

    @Bean
    public TopicExchange retryExchange() {
        return new TopicExchange(RETRY_EXCHANGE, true, false);
    }

    @Bean
    public TopicExchange deadLetterExchange() {
        return new TopicExchange(DLX_EXCHANGE, true, false);
    }

    @Bean
    public Queue orderNotificationsQueue() {
        return QueueBuilder.durable(ORDER_NOTIFICATIONS_QUEUE)
                .deadLetterExchange(DLX_EXCHANGE)
                .build();
    }

    @Bean
    public Queue retryDelayQueue() {
        return QueueBuilder.durable(RETRY_DELAY_QUEUE)
                .deadLetterExchange(MAIN_EXCHANGE)
                .build();
    }

    @Bean
    public Queue deadLetterQueue() {
        return QueueBuilder.durable(DLQ_QUEUE).build();
    }

    @Bean
    public Binding orderNotificationsBinding(
            final Queue orderNotificationsQueue,
            final TopicExchange mainEventsExchange) {
        return BindingBuilder.bind(orderNotificationsQueue)
                .to(mainEventsExchange)
                .with(ORDER_EVENT_BINDING_PATTERN);
    }

    @Bean
    public Binding retryDelayBinding(
            final Queue retryDelayQueue,
            final TopicExchange retryExchange) {
        return BindingBuilder.bind(retryDelayQueue)
                .to(retryExchange)
                .with("#");
    }

    @Bean
    public Binding deadLetterBinding(
            final Queue deadLetterQueue,
            final TopicExchange deadLetterExchange) {
        return BindingBuilder.bind(deadLetterQueue)
                .to(deadLetterExchange)
                .with("#");
    }
}
