# 11. Kafka

A refresher built on the outbox that was already here: `OutboxPublisher` now publishes to a real
broker, and a consumer projects the events back. `OutboxToKafkaTest` and `KafkaErrorHandlingTest`
run against an in-JVM broker - **no Docker, no Testcontainers**.

Kafka is off by default (`app.kafka.enabled=false`) so the repository still clones and runs with
nothing installed.

```bash
docker run --rm -p 9092:9092 apache/kafka:3.9.0
mvn spring-boot:run -Dspring-boot.run.arguments=--app.kafka.enabled=true
```

## The model, in the five facts that matter

1. **A topic is split into partitions.** A partition is an append-only log; a record's position in
   it is its **offset**.
2. **Ordering exists only within a partition.** There is no global order across a topic, ever.
3. **The key chooses the partition** (same key to same partition). So "ordered per customer" is
   something you get by keying on customer id, not something Kafka gives you.
4. **Partitions are the unit of parallelism.** One partition is consumed by at most one consumer in
   a group. Ten consumers on a three-partition topic means seven idle consumers.
5. **Consumers track offsets; the broker does not track "delivered".** Nothing is deleted when you
   read it. Retention is time or size based, and replay is just resetting an offset.

Points 2-4 are really one decision: **what you key by determines both your ordering guarantee and
your maximum parallelism.** This project keys by order number, so events for one order are strictly
ordered while different orders flow in parallel.

```java
new ProducerRecord<>(topic, message.getAggregateId(), payload)   // aggregate id = the key
```

Key too coarse (a constant) gives you one partition's throughput. Key too fine (a per-message id)
loses the ordering you wanted.

## Delivery semantics, honestly

| | What it means | How |
| --- | --- | --- |
| At most once | may be lost, never duplicated | commit offsets before processing |
| **At least once** | never lost, **may be duplicated** | commit after processing - design for this |
| Exactly once | neither | Kafka transactions, *Kafka-to-Kafka only* |

The thing people get wrong: **"exactly once" does not cover your database or your HTTP calls.**
Kafka's EOS makes a consume-transform-produce cycle atomic *within Kafka*. The moment your listener
writes a row, charges a card or sends an email, you are back to at-least-once and the only real
answer is an idempotent consumer.

So assume duplicates and make the effect idempotent. This project uses a table whose primary key is
the message id:

```java
if (processed.existsById(messageId)) { ack.acknowledge(); return; }  // replay: do nothing
handle(record, messageId);
processed.save(new ProcessedMessage(messageId, GROUP));              // PK enforces it
```

The database enforces uniqueness, not application logic - a check-then-act races against the other
consumer threads in the same group.

## Producer settings worth knowing

```yaml
producer:
  acks: all                                    # leader waits for all in-sync replicas
  properties:
    enable.idempotence: true                   # broker de-duplicates retries
    max.in.flight.requests.per.connection: 5   # safe above 1 ONLY with idempotence on
    linger.ms: 10                              # wait briefly to fill a batch
  batch-size: 32768
  compression-type: lz4
```

* `acks=all` is the only setting that does not silently lose data when a leader fails over. The
  throughput cost is small; the failure mode it prevents is invisible.
* `enable.idempotence` makes a retried send not produce a duplicate record (default since Kafka
  3.0). It is also what makes `max.in.flight > 1` safe - without it, a retry can reorder records
  *within a partition*, quietly breaking the one ordering guarantee you have.
* `linger.ms: 0` (the old default) sends one request per record. This is the most common cause of
  "Kafka is slow": it is not, it is being used one record at a time.

## Consumer settings worth knowing

```yaml
consumer:
  group-id: order-service-projections
  auto-offset-reset: earliest     # `latest` silently skips everything published before you started
  enable-auto-commit: false       # commit after processing, not on a timer
  max-poll-records: 50
  properties:
    max.poll.interval.ms: 300000
listener:
  ack-mode: manual_immediate
```

**`enable-auto-commit: false` is the important one.** With auto-commit the client commits offsets on
a timer *regardless of whether your code succeeded* - a message that threw can have its offset
committed and never be redelivered. That is at-most-once wearing at-least-once clothing.

**`max.poll.interval.ms` is the rebalance-storm setting.** If processing one poll takes longer than
this, the broker decides the consumer is dead and rebalances; the consumer then fails to commit,
gets the same batch again, takes too long again - forever, while lag climbs and nothing progresses.
If processing is slow, **lower `max-poll-records` before raising this.**

## The poison pill

One message that always fails. Without an error handler the container retries it forever and **the
partition stops** - everything behind it is blocked. The first symptom is lag climbing on exactly
one partition while the others look healthy.

```java
DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
        (record, ex) -> new TopicPartition(record.topic() + ".DLT", record.partition()));
DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, new FixedBackOff(200L, 2L));
handler.addNotRetryableExceptions(IllegalArgumentException.class);
```

Retry a bounded number of times, then republish to a dead-letter topic and commit - the partition
keeps flowing and the bad record is preserved rather than dropped.

Two things to get right:

* **Keep in-process retries small.** They block the partition. For anything long, use
  `@RetryableTopic`, which republishes to timed retry topics instead of blocking.
* **Do not retry what cannot succeed.** A deserialisation or validation failure fails identically
  every time; send it straight to the DLT.

> **Name the dead-letter topic explicitly.** The default suffix is not stable: spring-kafka 3.3
> appends `-dlt`, while plenty of documentation (and `@RetryableTopic`) says `.DLT`. This project
> spent twenty minutes watching `orders.events.test.DLT` while records piled up in
> `orders.events.test-dlt`, with recovery reporting success the whole time. A test found it; in
> production it would have been found by someone wondering where the dead letters went.

## Why the outbox, rather than just producing

You cannot atomically commit a database transaction and a Kafka send. Two-phase commit across a
database and a broker is not worth the pain, and Kafka transactions do not span your database.

So write the event into the **same transaction** as the business change, and let a poller publish it
afterwards.

```
placeOrder()  ─── one transaction ───▶  orders row + outbox row   COMMIT
                                                 │
OutboxPublisher ──claim──▶ publish to Kafka ──▶ mark published    (at-least-once)
```

The publish **blocks** on the broker acknowledgement, and the row is marked published only on
success - fire-and-forget there would silently downgrade the whole pattern to "sometimes". The
transaction is held open across network I/O, which is acceptable for a background poller with a
small batch and exactly what you must not do on a request thread.

See [04-transactions](04-transactions.md) for the surrounding transaction semantics.

## Testing without Docker

```java
@SpringBootTest
@EmbeddedKafka(partitions = 3, topics = { "orders.events.test", "orders.events.test.DLT" })
```

A real KRaft broker in the test JVM: real partitions, real offsets, real serialisation, about 25
seconds for the class. Testcontainers is better when you need the exact broker version and
configuration from production; `@EmbeddedKafka` is better when you want the mechanics covered on any
machine with a JDK.

Two things these tests had to learn:

* **Do not use `getSingleRecord` on a shared topic.** The H2 database is shared across the test JVM,
  so other classes leave outbox rows that this poll also publishes. Assert on *your* record by key -
  which is what a real consumer does anyway, since it never assumes it is alone on a topic.
* **Drive the poller explicitly** rather than waiting for `@Scheduled`. A test that sleeps until a
  timer fires is slow when it passes and flaky when it fails.

## Operationally, the one metric

**Consumer lag** - how far behind the end of each partition a group is. Everything else (throughput,
broker disk, request latency) is diagnosis; lag is the symptom that means customers are affected.
Alert on lag per partition, not per topic: one stuck partition behind a poison pill averages away to
nothing in a topic-level number.
