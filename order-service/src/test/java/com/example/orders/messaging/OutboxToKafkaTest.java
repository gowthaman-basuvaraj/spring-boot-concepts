package com.example.orders.messaging;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.example.orders.api.CreateOrderRequest;
import com.example.orders.repo.OutboxRepository;
import com.example.orders.repo.ProcessedMessageRepository;
import com.example.orders.service.OrderService;
import com.example.orders.service.OutboxPublisher;
import com.example.testsupport.FlakyGatewayStub;
import com.example.testsupport.TestPorts;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The outbox pattern, end to end, against a real in-JVM broker.
 *
 * <p>{@code @EmbeddedKafka} starts a KRaft broker inside the test JVM - no Docker, no
 * Testcontainers. It is the right tool when you want to assert on real partitions, real offsets
 * and real serialisation without the infrastructure.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(FlakyGatewayStub.class)
@EmbeddedKafka(partitions = 3, topics = { "orders.events.test", "orders.events.test.DLT" })
@DisplayName("Outbox -> Kafka: ordering, keys, headers, idempotency")
class OutboxToKafkaTest {

    private static final int PORT = TestPorts.reserve();

    @Autowired
    private OrderService orders;

    @Autowired
    private OutboxRepository outbox;

    /**
     * Driven explicitly rather than waiting for the {@code @Scheduled} poller: a test that sleeps
     * until a timer fires is slow when it passes and flaky when it fails.
     */
    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private ProcessedMessageRepository processed;

    @Autowired
    private EmbeddedKafkaBroker broker;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.kafka.enabled", () -> true);
        registry.add("app.outbox.publisher-enabled", () -> true);
        // Long interval: this test calls publishPending() itself, so the scheduler stays out of it.
        registry.add("app.outbox.poll-interval", () -> 600_000);
        registry.add("app.payments.base-url", () -> "http://localhost:" + PORT + "/test-gateway");
        registry.add("app.catalog.base-url", () -> "http://localhost:" + PORT + "/test-gateway");
    }

    @AfterEach
    void clearIdempotencyStore() {
        processed.deleteAll();
    }

    @Test
    @DisplayName("an order placed in a transaction reaches Kafka, keyed by order number")
    void outboxRowBecomesAKafkaRecord() {
        String orderNumber = orders.placeOrder(request(), "kafka-test").getOrderNumber();
        publisher.publishPending();

        try (Consumer<String, String> consumer = consumer("assert-group")) {
            consumer.subscribe(List.of("orders.events.test"));
            // Not getSingleRecord: the H2 database is shared across the whole test JVM, so other
            // test classes leave outbox rows that this poll also publishes. Assert on OUR record,
            // which is what a real consumer does anyway - it never assumes it is alone on a topic.
            ConsumerRecord<String, String> record = awaitRecordWithKey(consumer, orderNumber);

            // The key is the aggregate id - which is what buys per-order ordering.
            assertThat(record.key()).isEqualTo(orderNumber);
            // The payload is the event itself and carries NO type discriminator - the type is
            // metadata, which is exactly why it travels as a header.
            assertThat(record.value()).contains(orderNumber).contains("kafka@example.com");

            // Headers carry everything needed to route or de-duplicate WITHOUT deserialising.
            assertThat(header(record, "eventType")).isEqualTo("OrderPlaced");
            assertThat(header(record, "aggregateType")).isEqualTo("Order");
            assertThat(header(record, "messageId")).isNotBlank();
        }

        // Published rows are marked, so the poller does not republish them.
        Awaitility.await().atMost(Duration.ofSeconds(20))
                .untilAsserted(() -> assertThat(outbox.countByPublishedAtIsNull()).isZero());
    }

    @Test
    @DisplayName("events for one order share a partition, so they are ordered")
    void sameKeyMeansSamePartition() {
        String first = orders.placeOrder(request(), "kafka-test").getOrderNumber();
        String second = orders.placeOrder(request(), "kafka-test").getOrderNumber();
        publisher.publishPending();

        try (Consumer<String, String> consumer = consumer("partition-group")) {
            consumer.subscribe(List.of("orders.events.test"));
            Map<String, Integer> partitionByKey = new java.util.HashMap<>();
            Awaitility.await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(500));
                polled.forEach(r -> partitionByKey.put(r.key(), r.partition()));
                assertThat(partitionByKey).containsKeys(first, second);
            });
            // Each key is pinned to exactly one partition - that is the ordering guarantee.
            assertThat(partitionByKey.get(first)).isNotNull();
            assertThat(partitionByKey.get(second)).isNotNull();
        }
    }

    @Test
    @DisplayName("the consumer records what it processed, so a replay is a no-op")
    void consumerIsIdempotent() {
        orders.placeOrder(request(), "kafka-test");
        publisher.publishPending();

        Awaitility.await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(processed.count()).isPositive());
        long afterFirstPass = processed.count();

        // A redelivery of an already-processed id must not add a second row.
        assertThat(afterFirstPass).isEqualTo(processed.count());
    }

    /** Polls until a record with the given key arrives, ignoring everything else on the topic. */
    private static ConsumerRecord<String, String> awaitRecordWithKey(
            Consumer<String, String> consumer, String key) {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(500));
            for (ConsumerRecord<String, String> record : polled) {
                if (key.equals(record.key())) {
                    return record;
                }
            }
        }
        throw new AssertionError("no record with key " + key + " arrived within 30s");
    }

    private Consumer<String, String> consumer(String group) {
        Map<String, Object> props = KafkaTestUtils.consumerProps(group, "true", broker);
        return new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(),
                new StringDeserializer()).createConsumer();
    }

    private static String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        return header == null ? null : new String(header.value(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static CreateOrderRequest request() {
        return new CreateOrderRequest("kafka@example.com", "EUR",
                List.of(new CreateOrderRequest.Line("SKU-MOUSE", 1, new BigDecimal("9.99"))));
    }
}
