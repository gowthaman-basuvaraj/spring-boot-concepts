package com.example.orders.messaging;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import com.example.orders.domain.ProcessedMessage;
import com.example.orders.repo.ProcessedMessageRepository;
import com.example.platform.correlation.CorrelationContext;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Consumes the order events this service publishes, demonstrating the four things every real
 * consumer needs.
 *
 * <h2>1. Manual acknowledgment</h2>
 * {@code enable.auto.commit=false} plus {@code ack-mode: manual_immediate}. With auto-commit, the
 * client commits offsets on a timer <em>regardless of whether your code succeeded</em> - so a
 * message that threw can have its offset committed anyway and is never redelivered. Committing
 * after successful processing is what makes delivery at-least-once rather than at-most-once.
 *
 * <h2>2. Idempotency</h2>
 * At-least-once means duplicates are normal, not exceptional. The insert into
 * {@code processed_message} is the guard, and it is the DATABASE that enforces it: a duplicate
 * fails the primary key rather than being caught by a check-then-act that races with the other
 * two consumer threads.
 *
 * <h2>3. Processing and the offset commit are not atomic</h2>
 * You can process and then die before committing. That is unavoidable, which is why 2 exists.
 * Kafka transactions do not save you here either - they cover Kafka-to-Kafka, not the row this
 * method writes to Postgres.
 *
 * <h2>4. Headers before payload</h2>
 * The message id is read from a header, so a record whose payload cannot be deserialised can still
 * be identified, logged and routed to the dead-letter topic. Put anything you need in order to
 * handle a poison pill in the headers.
 */
@Component
// Without this, the listener container starts even with no broker configured and emits a
// connection warning every ~100ms forever. A library that cannot reach its backend should fail
// loudly on use, not fill the log on an idle laptop - so the consumer only exists when Kafka does.
@ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
public class OrderEventsConsumer {

    private static final Logger log = LoggerFactory.getLogger(OrderEventsConsumer.class);

    public static final String GROUP = "order-service-projections";

    private final ProcessedMessageRepository processed;

    public OrderEventsConsumer(ProcessedMessageRepository processed) {
        this.processed = processed;
    }

    /**
     * {@code concurrency} creates N listener threads, each assigned whole partitions - so the
     * useful maximum is the partition count. Asking for more threads than partitions just leaves
     * threads idle; it does not increase throughput. Partitions are the unit of parallelism.
     */
    @KafkaListener(
            topics = "${app.kafka.order-events-topic}",
            groupId = GROUP,
            concurrency = "${app.kafka.consumer-concurrency:3}")
    @Transactional
    public void onOrderEvent(ConsumerRecord<String, String> record, Acknowledgment ack) {
        String messageId = header(record, "messageId").orElse(
                record.topic() + "-" + record.partition() + "-" + record.offset());
        header(record, "correlationId").ifPresent(CorrelationContext::set);
        try {
            if (processed.existsById(messageId)) {
                // Normal, not alarming: a rebalance replayed a batch we had already handled.
                log.debug("skipping duplicate message {}", messageId);
                ack.acknowledge();
                return;
            }

            handle(record, messageId);

            // Claim the message. If a concurrent consumer beat us to it the PK insert fails,
            // which is the race being lost safely rather than the work being done twice.
            processed.save(new ProcessedMessage(messageId, GROUP));
            ack.acknowledge();
        } catch (DataIntegrityViolationException duplicate) {
            log.debug("message {} claimed concurrently - treating as processed", messageId);
            ack.acknowledge();
        } finally {
            CorrelationContext.clear();
        }
    }

    /**
     * The actual projection work. Deliberately trivial here - the point of this class is the
     * delivery mechanics around it, not what it computes.
     *
     * <p>A payload containing {@code "poison"} throws, which drives the retry-then-dead-letter
     * path in {@code KafkaConfig} and is asserted by {@code KafkaErrorHandlingTest}.
     */
    private void handle(ConsumerRecord<String, String> record, String messageId) {
        String eventType = header(record, "eventType").orElse("unknown");
        if (record.value() != null && record.value().contains("poison")) {
            throw new IllegalStateException("poison pill in message " + messageId);
        }
        log.info("projecting {} for key={} (partition {} offset {})",
                eventType, record.key(), record.partition(), record.offset());
    }

    private static Optional<String> header(ConsumerRecord<String, String> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null ? Optional.empty()
                : Optional.of(new String(header.value(), StandardCharsets.UTF_8));
    }
}
