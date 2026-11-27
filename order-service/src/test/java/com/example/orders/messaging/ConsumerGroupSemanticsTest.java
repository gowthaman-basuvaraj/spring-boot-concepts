package com.example.orders.messaging;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Consumer group and offset semantics, asserted rather than recalled.
 *
 * <p>Every claim in the "consumer groups" and "crash and restart" sections of
 * {@code docs/11-kafka.md} is pinned here. Closing a consumer without committing is how these
 * tests simulate a crash: from the broker's point of view there is no difference between a process
 * that died and one that stopped polling without committing - which is exactly why a crash replays.
 *
 * <p>No Spring application context, just an embedded broker and plain clients, so the mechanics are
 * visible with no framework in the way. One partition, for deterministic ordering.
 */
@SpringJUnitConfig
@EmbeddedKafka(partitions = 1, topics = ConsumerGroupSemanticsTest.TOPIC)
@DisplayName("Consumer groups: offsets, crash and restart, fan-out")
class ConsumerGroupSemanticsTest {

    static final String TOPIC = "group-semantics";

    private static final java.util.concurrent.atomic.AtomicInteger SEQ =
            new java.util.concurrent.atomic.AtomicInteger();

    @Autowired
    private EmbeddedKafkaBroker broker;

    /**
     * A fresh topic per test method.
     *
     * <p>The first version of this class shared one topic across all six tests, and every test
     * after the first saw its predecessors' records - the same shared-mutable-state failure
     * described in {@code docs/06-testing.md}, in its most literal form. A topic is global state;
     * give each test its own.
     */
    private String topic;

    @org.junit.jupiter.api.BeforeEach
    void freshTopic() {
        this.topic = TOPIC + "-" + SEQ.incrementAndGet();
        broker.addTopics(new org.apache.kafka.clients.admin.NewTopic(topic, 1, (short) 1));
    }

    @Test
    @DisplayName("a committed offset is the NEXT offset to read, not the last one read")
    void committedOffsetIsNextToRead() {
        produce("a", "b", "c");                       // offsets 0, 1, 2

        try (Consumer<String, String> consumer = consumer("g-offsets")) {
            consumer.subscribe(List.of(topic));
            assertThat(drain(consumer, 3)).extracting(ConsumerRecord::offset)
                    .containsExactly(0L, 1L, 2L);

            consumer.commitSync();

            // THE off-by-one that trips everyone up: having processed offset 2, the committed
            // position is 3. A committed offset answers "where do I resume?", not "what did I do?".
            assertThat(committedOffset(consumer)).isEqualTo(3L);
        }
    }

    @Test
    @DisplayName("crash before committing: the batch is redelivered to the restarted consumer")
    void crashBeforeCommitReplaysTheBatch() {
        produce("x", "y");

        // First instance: processes both, then dies without committing.
        try (Consumer<String, String> crashing = consumer("g-crash")) {
            crashing.subscribe(List.of(topic));
            assertThat(drain(crashing, 2)).hasSize(2);
            // no commitSync() - this IS the crash
        }

        // The replacement, same group.id, gets the SAME records again. This is why at-least-once
        // is the default, and why a consumer must be idempotent.
        try (Consumer<String, String> restarted = consumer("g-crash")) {
            restarted.subscribe(List.of(topic));
            assertThat(drain(restarted, 2)).extracting(ConsumerRecord::value)
                    .containsExactly("x", "y");
        }
    }

    @Test
    @DisplayName("crash after committing: the restarted consumer resumes, it does not replay")
    void commitBeforeCrashResumesCleanly() {
        produce("p", "q");

        try (Consumer<String, String> first = consumer("g-resume")) {
            first.subscribe(List.of(topic));
            assertThat(drain(first, 2)).hasSize(2);
            first.commitSync();
        }

        produce("r");   // arrives while the consumer is down

        try (Consumer<String, String> restarted = consumer("g-resume")) {
            restarted.subscribe(List.of(topic));
            // Only the new record: the committed position survived the restart.
            assertThat(drain(restarted, 1)).extracting(ConsumerRecord::value).containsExactly("r");
        }
    }

    @Test
    @DisplayName("a different group.id replays from the beginning (auto.offset.reset=earliest)")
    void newGroupIdStartsOver() {
        produce("1", "2", "3");

        try (Consumer<String, String> original = consumer("g-original")) {
            original.subscribe(List.of(topic));
            drain(original, 3);
            original.commitSync();
        }

        // Offsets are stored per (group, topic, partition). A new group has none, so
        // auto.offset.reset decides - and `earliest` means the full history. Renaming a group id
        // is therefore a full replay: a deploy-time foot-gun, and also a recovery tool.
        try (Consumer<String, String> fresh = consumer("g-brand-new")) {
            fresh.subscribe(List.of(topic));
            assertThat(drain(fresh, 3)).extracting(ConsumerRecord::value)
                    .containsExactly("1", "2", "3");
        }
    }

    @Test
    @DisplayName("two groups each receive every message - groups are independent")
    void groupsAreIndependent() {
        produce("m1", "m2");

        try (Consumer<String, String> groupA = consumer("g-fanout-a");
                Consumer<String, String> groupB = consumer("g-fanout-b")) {
            groupA.subscribe(List.of(topic));
            groupB.subscribe(List.of(topic));

            // Reading does not consume. Both groups see the whole stream: fan-out needs no extra
            // topic and no extra copy, just another group id.
            assertThat(drain(groupA, 2)).extracting(ConsumerRecord::value)
                    .containsExactly("m1", "m2");
            assertThat(drain(groupB, 2)).extracting(ConsumerRecord::value)
                    .containsExactly("m1", "m2");
        }
    }

    @Test
    @DisplayName("lag = log end offset - committed offset")
    void lagIsTheDifference() {
        produce("l1", "l2", "l3", "l4");

        try (Consumer<String, String> consumer = consumer("g-lag")) {
            consumer.subscribe(List.of(topic));
            drain(consumer, 2);                    // process only two of the four
            consumer.commitSync(Map.of(partition(), new OffsetAndMetadata(2L)));

            long end = consumer.endOffsets(List.of(partition())).get(partition());
            long committed = committedOffset(consumer);

            // This subtraction is the only Kafka number worth paging someone about.
            assertThat(end).isEqualTo(4L);
            assertThat(committed).isEqualTo(2L);
            assertThat(end - committed).isEqualTo(2L);
        }
    }

    // ---------------------------------------------------------------- helpers

    private TopicPartition partition() {
        return new TopicPartition(topic, 0);
    }

    private long committedOffset(Consumer<String, String> consumer) {
        return consumer.committed(java.util.Set.of(partition())).get(partition()).offset();
    }

    private void produce(String... values) {
        Map<String, Object> props = KafkaTestUtils.producerProps(broker);
        try (Producer<String, String> producer = new DefaultKafkaProducerFactory<String, String>(
                props, new StringSerializer(), new StringSerializer()).createProducer()) {
            for (String value : values) {
                producer.send(new ProducerRecord<>(topic, "k", value));
            }
            producer.flush();
        }
    }

    private Consumer<String, String> consumer(String groupId) {
        // "false" = do NOT auto-commit. These tests control commits explicitly, which is the only
        // way to demonstrate what a commit actually does.
        Map<String, Object> props = KafkaTestUtils.consumerProps(groupId, "false", broker);
        return new DefaultKafkaConsumerFactory<>(props, new StringDeserializer(),
                new StringDeserializer()).createConsumer();
    }

    private static List<ConsumerRecord<String, String>> drain(Consumer<String, String> consumer,
            int expected) {
        List<ConsumerRecord<String, String>> collected = new ArrayList<>();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (collected.size() < expected && System.nanoTime() < deadline) {
            ConsumerRecords<String, String> polled = consumer.poll(Duration.ofMillis(300));
            polled.forEach(collected::add);
        }
        return collected;
    }
}
