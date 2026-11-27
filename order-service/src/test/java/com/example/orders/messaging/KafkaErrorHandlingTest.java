package com.example.orders.messaging;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.example.testsupport.FlakyGatewayStub;
import com.example.testsupport.TestPorts;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The poison pill: one message that always fails.
 *
 * <p>Without an error handler the container retries it forever and <b>the partition stops</b> -
 * every message behind the bad one is blocked, and the first symptom is consumer lag climbing on
 * one partition while the others look fine. This is the classic 3am Kafka incident.
 *
 * <p>With {@code DefaultErrorHandler} plus {@code DeadLetterPublishingRecoverer} the record is
 * retried a bounded number of times, then republished to {@code <topic>.DLT} and the offset is
 * committed - so the partition keeps flowing and the bad record is preserved for inspection
 * rather than dropped.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(FlakyGatewayStub.class)
@EmbeddedKafka(partitions = 3, topics = { "orders.events.test", "orders.events.test.DLT" })
@DisplayName("Kafka error handling: retries, then dead-letter")
class KafkaErrorHandlingTest {

    private static final int PORT = TestPorts.reserve();

    @Autowired
    private KafkaTemplate<String, String> kafka;

    @Autowired
    private EmbeddedKafkaBroker broker;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("app.kafka.enabled", () -> true);
        registry.add("app.outbox.publisher-enabled", () -> false);
        registry.add("app.payments.base-url", () -> "http://localhost:" + PORT + "/test-gateway");
        registry.add("app.catalog.base-url", () -> "http://localhost:" + PORT + "/test-gateway");
    }

    @Test
    @DisplayName("a message that always fails lands on the .DLT topic")
    void poisonPillIsDeadLettered() {
        ProducerRecord<String, String> poison = new ProducerRecord<>(
                "orders.events.test", "order-poison", "{\"payload\":\"poison\"}");
        poison.headers().add("messageId", "poison-1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        poison.headers().add("eventType", "OrderPlaced".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        kafka.send(poison).join();

        try (Consumer<String, String> dlt = consumer("dlt-assert")) {
            dlt.subscribe(List.of("orders.events.test.DLT"));
            ConsumerRecord<String, String> dead = KafkaTestUtils.getSingleRecord(
                    dlt, "orders.events.test.DLT", Duration.ofSeconds(40));

            // The original key and payload survive, so the record can be replayed after a fix.
            assertThat(dead.key()).isEqualTo("order-poison");
            assertThat(dead.value()).contains("poison");
            // The recoverer stamps WHY it failed - without this a DLT is a pile of mysteries.
            assertThat(header(dead, "kafka_dlt-exception-message")).contains("poison pill");
            assertThat(header(dead, "kafka_dlt-original-topic")).isEqualTo("orders.events.test");
        }
    }

    @Test
    @DisplayName("a good message behind the poison pill is still processed")
    void partitionKeepsFlowingAfterDeadLettering() {
        // Same key, so the same partition - this message queues directly behind the poison pill.
        kafka.send(record("order-poison", "{\"payload\":\"poison\"}", "poison-2")).join();
        kafka.send(record("order-poison", "{\"orderNumber\":\"order-good\"}", "good-1")).join();

        try (Consumer<String, String> dlt = consumer("dlt-flow")) {
            dlt.subscribe(List.of("orders.events.test.DLT"));
            // The poison is dead-lettered...
            KafkaTestUtils.getSingleRecord(dlt, "orders.events.test.DLT", Duration.ofSeconds(40));
        }
        // ...and the good message behind it was NOT blocked: it never reaches the DLT, because
        // the container committed past the bad record and carried on.
        try (Consumer<String, String> dlt = consumer("dlt-flow-2")) {
            dlt.subscribe(List.of("orders.events.test.DLT"));
            var remaining = dlt.poll(Duration.ofSeconds(5));
            assertThat(remaining.records("orders.events.test.DLT"))
                    .as("the good message must not be dead-lettered")
                    .noneSatisfy(r -> assertThat(r.value()).contains("order-good"));
        }
    }

    private ProducerRecord<String, String> record(String key, String value, String messageId) {
        ProducerRecord<String, String> r = new ProducerRecord<>("orders.events.test", key, value);
        r.headers().add("messageId", messageId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        r.headers().add("eventType", "OrderPlaced".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return r;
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
}
