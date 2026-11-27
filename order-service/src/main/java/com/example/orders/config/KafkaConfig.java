package com.example.orders.config;

import java.time.Duration;

import com.example.orders.messaging.KafkaOutboxDestination;
import com.example.orders.messaging.LoggingOutboxDestination;
import com.example.orders.messaging.OutboxDestination;

import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Kafka wiring. Everything broker-facing is behind {@code app.kafka.enabled}, which defaults to
 * false so the repository stays clonable and runnable with nothing installed.
 */
@Configuration(proxyBeanMethods = false)
public class KafkaConfig {

    private static final Logger log = LoggerFactory.getLogger(KafkaConfig.class);

    /**
     * The no-broker default.
     *
     * <p>Note the condition: {@code havingValue = "false", matchIfMissing = true}, making this and
     * {@link #kafkaOutboxDestination} mutually exclusive on the same property.
     *
     * <p>The first attempt used {@code @ConditionalOnMissingBean(OutboxDestination.class)} here,
     * and the context failed with {@code NoUniqueBeanDefinitionException} - both beans were
     * registered. That annotation is only trustworthy <b>inside auto-configuration</b>, where
     * processing order is defined by {@code before}/{@code after}; in an application
     * {@code @Configuration} class the order in which bean definitions are seen is not guaranteed,
     * so "is a bean of this type already registered?" is a coin flip. In application code, make
     * the conditions mutually exclusive instead.
     */
    @Bean
    @ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "false",
            matchIfMissing = true)
    OutboxDestination loggingOutboxDestination() {
        return new LoggingOutboxDestination();
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
    OutboxDestination kafkaOutboxDestination(KafkaTemplate<String, String> kafka,
            @Value("${app.kafka.order-events-topic}") String topic,
            @Value("${app.kafka.send-timeout:10s}") Duration sendTimeout) {
        log.info("outbox will publish to Kafka topic {}", topic);
        return new KafkaOutboxDestination(kafka, topic, sendTimeout);
    }

    /**
     * Topics are created here only to make local development pleasant.
     *
     * <p>In production, auto-creation should be <b>off</b> at the broker
     * ({@code auto.create.topics.enable=false}) and topics created deliberately. A typo in a topic
     * name should fail loudly, not silently create a one-partition topic that quietly caps your
     * throughput forever - partition count is painful to change later, because increasing it
     * re-maps keys to partitions and breaks the per-key ordering you were relying on.
     */
    @Bean
    @ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
    NewTopic orderEventsTopic(@Value("${app.kafka.order-events-topic}") String topic,
            @Value("${app.kafka.partitions:3}") int partitions) {
        return TopicBuilder.name(topic).partitions(partitions).replicas(1).build();
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
    NewTopic orderEventsDeadLetterTopic(@Value("${app.kafka.order-events-topic}") String topic,
            @Value("${app.kafka.partitions:3}") int partitions) {
        // DefaultErrorHandler's recoverer appends ".DLT" unless told otherwise, and it needs the
        // same partition count: it publishes to the SAME partition number the record came from.
        return TopicBuilder.name(topic + ".DLT").partitions(partitions).replicas(1).build();
    }

    /**
     * What happens when a listener throws.
     *
     * <p>Without an error handler the container retries the record forever, blocking that
     * partition - one bad message stops everything behind it. This is the "poison pill" that takes
     * a consumer group down at 3am.
     *
     * <p>{@link DefaultErrorHandler} retries with a backoff and then hands the record to a
     * recoverer. {@link DeadLetterPublishingRecoverer} republishes it to {@code <topic>.DLT} with
     * the original exception in the headers, and the container then commits the offset and moves
     * on - the partition keeps flowing.
     *
     * <p>Two things to get right:
     * <ul>
     *   <li><b>Keep the retry count small.</b> These retries are in-process and block the
     *       partition. For anything long, use {@code @RetryableTopic}, which re-publishes to
     *       timed retry topics instead of blocking.</li>
     *   <li><b>Do not retry what cannot succeed.</b> A deserialisation failure or a validation
     *       error will fail identically every time; {@code addNotRetryableExceptions} sends it
     *       straight to the DLT instead of burning the backoff.</li>
     * </ul>
     */
    @Bean
    @ConditionalOnProperty(prefix = "app.kafka", name = "enabled", havingValue = "true")
    DefaultErrorHandler kafkaErrorHandler(KafkaOperations<String, String> template) {
        // The destination is stated EXPLICITLY rather than relying on the library default.
        // That default is not stable across versions: spring-kafka 3.3 appends "-dlt", while
        // plenty of documentation (and @RetryableTopic) says ".DLT". This project lost twenty
        // minutes to dead letters arriving in `orders.events.test-dlt` while the test watched
        // `orders.events.test.DLT`, with recovery reporting success the whole time. Name the
        // topic you mean; a silent relocation of your dead letters is not a thing to discover
        // during an incident.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, exception) -> new org.apache.kafka.common.TopicPartition(
                        record.topic() + ".DLT", record.partition()));

        // 2 retries, 200ms apart, then dead-letter it.
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, new FixedBackOff(200L, 2L));
        handler.addNotRetryableExceptions(IllegalArgumentException.class);
        handler.setLogLevel(org.springframework.kafka.KafkaException.Level.WARN);
        return handler;
    }
}
