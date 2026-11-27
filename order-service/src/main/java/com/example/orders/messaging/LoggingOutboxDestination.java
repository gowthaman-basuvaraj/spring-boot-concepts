package com.example.orders.messaging;

import com.example.orders.domain.OutboxMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The no-broker default: log and pretend. Keeps the application runnable out of the box.
 *
 * <p>Backed off by {@code KafkaOutboxDestination} as soon as {@code app.kafka.enabled=true}.
 */
public class LoggingOutboxDestination implements OutboxDestination {

    private static final Logger log = LoggerFactory.getLogger(LoggingOutboxDestination.class);

    @Override
    public void publish(OutboxMessage message) {
        log.info("[no broker] would publish {} {}/{} key={}", message.getEventType(),
                message.getAggregateType(), message.getId(), message.getAggregateId());
    }

    @Override
    public String describe() {
        return "logging (set app.kafka.enabled=true for Kafka)";
    }
}
