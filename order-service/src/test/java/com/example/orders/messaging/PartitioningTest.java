package com.example.orders.messaging;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewPartitions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Partitioning: what the key buys you, and the one operation that takes it away.
 *
 * <p>The claims in the "partitioning" section of {@code docs/11-kafka.md} are pinned here,
 * including the expensive one - that <b>increasing the partition count re-maps existing keys</b>,
 * silently breaking the per-key ordering everything upstream was relying on.
 */
@SpringJUnitConfig
@EmbeddedKafka(partitions = 4, topics = PartitioningTest.TOPIC)
@DisplayName("Partitioning: keys, spread, and the cost of adding partitions")
class PartitioningTest {

    static final String TOPIC = "partitioning";

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired
    private EmbeddedKafkaBroker broker;

    private String topic;

    @BeforeEach
    void freshTopic() {
        this.topic = TOPIC + "-" + SEQ.incrementAndGet();
    }

    @Test
    @DisplayName("the same key always lands on the same partition - that IS the ordering guarantee")
    void sameKeySamePartition() {
        createTopic(topic, 4);

        Set<Integer> partitions = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            partitions.add(send(topic, "order-42", "event-" + i).partition());
        }

        // 20 sends, one partition. Ordering within a key is a consequence of this and nothing else.
        assertThat(partitions).hasSize(1);
    }

    @Test
    @DisplayName("different keys spread across partitions, which is where parallelism comes from")
    void differentKeysSpread() {
        createTopic(topic, 4);

        Set<Integer> partitions = new HashSet<>();
        for (int i = 0; i < 200; i++) {
            partitions.add(send(topic, "order-" + i, "payload").partition());
        }

        // All four partitions used: the key space spreads, so consumers can work in parallel.
        assertThat(partitions).containsExactlyInAnyOrder(0, 1, 2, 3);
    }

    @Test
    @DisplayName("a single hot key is a hot PARTITION - adding consumers cannot help")
    void hotKeyMeansHotPartition() {
        createTopic(topic, 4);

        List<Integer> partitions = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            // One celebrity customer, or a default like "SYSTEM", or a null-ish sentinel.
            partitions.add(send(topic, "VIP", "payload-" + i).partition());
        }

        // Every record on one partition means one consumer thread, no matter how many you deploy.
        // The fix is a better key (or a composite one), never more consumers.
        assertThat(new HashSet<>(partitions)).hasSize(1);
        assertThat(partitions).hasSize(50);
    }

    @Test
    @DisplayName("INCREASING the partition count re-maps existing keys and breaks their ordering")
    void addingPartitionsRemapsKeys() {
        createTopic(topic, 2);

        // Find a key whose partition changes when the topic grows. The partition is
        // murmur2(key) % partitionCount, so changing the divisor moves most keys.
        Map<String, Integer> before = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 40; i++) {
            String key = "order-" + i;
            before.put(key, send(topic, key, "before").partition());
        }

        increasePartitions(topic, 4);

        Map<String, Integer> after = new java.util.LinkedHashMap<>();
        before.keySet().forEach(key -> after.put(key, send(topic, key, "after").partition()));

        List<String> moved = before.keySet().stream()
                .filter(key -> !before.get(key).equals(after.get(key)))
                .toList();

        // About half the keys move. For each one, its "before" records are on the old partition
        // and its "after" records on the new one - so a consumer reading them in partition order
        // no longer sees that key in order. There is no migration and no warning; the guarantee
        // simply stops holding.
        System.out.println(">>> keys that moved: " + moved.size() + " of " + before.size()
                + " -> e.g. " + moved.stream().limit(3).toList());
        assertThat(moved)
                .as("increasing partitions must re-map a substantial share of keys")
                .isNotEmpty();
        assertThat(moved.size())
                .as("roughly half of 40 keys should move when going from 2 to 4 partitions")
                .isBetween(5, 35);
    }

    // ---------------------------------------------------------------- helpers

    private void createTopic(String name, int partitions) {
        broker.addTopics(new NewTopic(name, partitions, (short) 1));
    }

    private void increasePartitions(String name, int total) {
        try (Admin admin = Admin.create(Map.of("bootstrap.servers", broker.getBrokersAsString()))) {
            admin.createPartitions(Map.of(name, NewPartitions.increaseTo(total))).all()
                    .get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        } catch (Exception ex) {
            throw new IllegalStateException("could not grow " + name + " to " + total, ex);
        }
    }

    private RecordMetadata send(String topic, String key, String value) {
        Map<String, Object> props = KafkaTestUtils.producerProps(broker);
        try (Producer<String, String> producer = new DefaultKafkaProducerFactory<String, String>(
                props, new StringSerializer(), new StringSerializer()).createProducer()) {
            return producer.send(new ProducerRecord<>(topic, key, value))
                    .get(30, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        } catch (Exception ex) {
            throw new IllegalStateException("send failed", ex);
        }
    }
}
