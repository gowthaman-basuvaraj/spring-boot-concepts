package com.example.orders.messaging;

import com.example.orders.domain.OutboxMessage;

/**
 * Where outbox rows go once they have been claimed.
 *
 * <p>An interface rather than a direct {@code KafkaTemplate} call, for two reasons:
 * <ul>
 *   <li><b>The repository stays runnable with no broker.</b> The default implementation logs, so
 *       {@code mvn spring-boot:run} works on a laptop with nothing installed. Set
 *       {@code app.kafka.enabled=true} and the Kafka implementation takes over - the same
 *       {@code @ConditionalOnMissingBean} shape the platform starter uses.</li>
 *   <li><b>The outbox pattern is broker-agnostic.</b> Nothing about writing a row in the business
 *       transaction and publishing it afterwards is specific to Kafka; it works identically for
 *       SNS, RabbitMQ or an HTTP webhook. Keeping the seam visible says so.</li>
 * </ul>
 */
public interface OutboxDestination {

    /**
     * Publish one message, blocking until the broker has acknowledged it.
     *
     * <p>Blocking is deliberate. The caller marks the row published only if this returns normally,
     * so a silent fire-and-forget send would let the poller mark rows published that never reached
     * the broker - which converts the outbox from "at least once" into "sometimes".
     *
     * @throws RuntimeException if the broker did not acknowledge; the row stays unpublished and is
     *         retried on the next poll
     */
    void publish(OutboxMessage message);

    /** Short label for logs and the actuator view. */
    String describe();
}
