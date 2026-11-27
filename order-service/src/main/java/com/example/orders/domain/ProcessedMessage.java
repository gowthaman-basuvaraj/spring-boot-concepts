package com.example.orders.domain;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * The consumer-side half of at-least-once delivery.
 *
 * <p>Kafka gives you at-least-once. Not "usually once" - genuinely more than once, routinely:
 * a rebalance after processing but before the offset commit replays the batch; a consumer killed
 * mid-poll replays; a retry after a transient failure replays. The broker cannot fix this for you,
 * and neither can Kafka transactions once a side effect leaves the cluster (a row written, an email
 * sent, a card charged).
 *
 * <p>So the consumer must be idempotent, and the durable way to be idempotent is to remember what
 * you have already handled. The primary key IS the message id, so a replay fails to insert rather
 * than processing twice - the database enforces it, not application logic that can race with itself.
 *
 * <p>In production this table needs a retention job: it grows with every message forever. Delete
 * rows older than your maximum possible redelivery window (retention + consumer downtime), not
 * older than "a few days because it looked big".
 */
@Entity
@Table(name = "processed_message")
public class ProcessedMessage {

    @Id
    @Column(name = "message_id", length = 100)
    private String messageId;

    @Column(name = "consumer_group", nullable = false, length = 100)
    private String consumerGroup;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt = Instant.now();

    protected ProcessedMessage() {
    }

    public ProcessedMessage(String messageId, String consumerGroup) {
        this.messageId = messageId;
        this.consumerGroup = consumerGroup;
    }

    public String getMessageId() {
        return messageId;
    }

    public String getConsumerGroup() {
        return consumerGroup;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }
}
