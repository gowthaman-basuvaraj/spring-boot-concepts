package com.example.orders.messaging;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.example.orders.domain.OutboxMessage;
import com.example.platform.correlation.CorrelationContext;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

/**
 * Publishes outbox rows to Kafka.
 *
 * <h2>The key is the whole design</h2>
 * The record key is the <b>aggregate id</b> - the order number. Kafka guarantees ordering only
 * <em>within a partition</em>, and the default partitioner sends equal keys to the same partition.
 * So keying by order number means every event for one order is strictly ordered, while different
 * orders spread across partitions and process in parallel. That is the entire ordering story, and
 * it is one line of code:
 *
 * <pre>new ProducerRecord&lt;&gt;(topic, message.getAggregateId(), payload)</pre>
 *
 * Key by something too coarse (a constant) and you have one partition's worth of throughput. Key by
 * something too fine (the message id) and you lose per-order ordering. Key by the thing whose
 * ordering you actually care about.
 *
 * <h2>Headers, not envelope fields</h2>
 * Event type, message id and correlation id travel as headers so a consumer can route or
 * de-duplicate <em>without deserialising the payload</em> - which matters when the payload is the
 * thing that fails to deserialise.
 *
 * <h2>Why this blocks</h2>
 * {@code send()} is asynchronous and returns a future. Not waiting for it is the classic way to
 * lose messages: the poller marks the row published, the send fails afterwards, and the event is
 * gone. We wait, and let the exception propagate so the row stays unpublished and is retried.
 */
public class KafkaOutboxDestination implements OutboxDestination {

    private static final Logger log = LoggerFactory.getLogger(KafkaOutboxDestination.class);

    private final KafkaTemplate<String, String> kafka;
    private final String topic;
    private final Duration sendTimeout;

    public KafkaOutboxDestination(KafkaTemplate<String, String> kafka, String topic, Duration sendTimeout) {
        this.kafka = kafka;
        this.topic = topic;
        this.sendTimeout = sendTimeout;
    }

    @Override
    public void publish(OutboxMessage message) {
        ProducerRecord<String, String> record =
                new ProducerRecord<>(topic, message.getAggregateId(), message.getPayload());
        record.headers().add("eventType", bytes(message.getEventType()));
        record.headers().add("aggregateType", bytes(message.getAggregateType()));
        // The consumer's idempotency key. Stable across redeliveries because it is the outbox row
        // id - which is exactly what makes at-least-once survivable on the other side.
        record.headers().add("messageId", bytes(String.valueOf(message.getId())));
        String correlationId = CorrelationContext.get();
        if (correlationId != null) {
            record.headers().add("correlationId", bytes(correlationId));
        }

        try {
            SendResult<String, String> result =
                    kafka.send(record).get(sendTimeout.toMillis(), TimeUnit.MILLISECONDS);
            log.debug("published outbox {} to {}-{}@{}", message.getId(),
                    result.getRecordMetadata().topic(),
                    result.getRecordMetadata().partition(),
                    result.getRecordMetadata().offset());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();   // never swallow an interrupt
            throw new IllegalStateException("interrupted publishing outbox " + message.getId(), ex);
        } catch (ExecutionException | TimeoutException ex) {
            // Leaves the row unpublished on purpose: the next poll retries it.
            throw new IllegalStateException("failed to publish outbox " + message.getId(), ex);
        }
    }

    private static byte[] bytes(String value) {
        return value == null ? new byte[0] : value.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public String describe() {
        return "kafka topic " + topic;
    }
}
