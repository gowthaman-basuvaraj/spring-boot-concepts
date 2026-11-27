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

## Partitioning in practice

The partition is chosen by the producer, not the broker:

```
partition = murmur2(serialize(key)) % numberOfPartitions      // key present
partition = sticky batch, rotating                            // key absent (null)
```

Two consequences, both asserted in `PartitioningTest`:

* **Same key, same partition** - 20 sends with key `order-42` all landed on one partition. Ordering
  within a key is a consequence of this arithmetic and nothing else.
* **A null key means no ordering guarantee at all.** Modern clients batch null-key records
  "stickily" (fill one partition's batch, then move on) rather than strict round-robin. Good for
  throughput, useless if you needed order.

### Choosing the partition count

| Force | Pushes toward |
| --- | --- |
| Consumer parallelism (one partition serves at most one consumer per group) | more |
| Throughput per partition is finite | more |
| Rebalance time, broker file handles, memory, replication overhead | fewer |
| Ordering scope - more partitions means finer-grained ordering only | - |

A workable default is "enough for your peak consumer count, plus headroom". Over-provisioning
modestly is far cheaper than the alternative, because of this:

### Increasing the partition count re-maps existing keys

The one genuinely expensive partitioning mistake. `numberOfPartitions` is the divisor, so changing
it moves most keys to a different partition.

Measured, not estimated - `PartitioningTest#addingPartitionsRemapsKeys` grows a topic from 2 to 4
partitions and reports:

```
>>> keys that moved: 23 of 40
```

For each of those 23 keys, its older records sit on the old partition and its newer records on the
new one. A consumer reading each partition in order **no longer sees that key in order**. There is
no migration, no rebalance of old data, and no warning - the guarantee just stops holding, and
nothing in your application logs says so.

Practical consequences:

* Size the topic for growth rather than planning to resize it.
* If you must grow it, the safe routes are: drain the topic first, or create a new topic and migrate
  consumers, or accept the ordering break knowingly during a quiet window.
* You cannot *decrease* partitions at all. That needs a new topic.

### Partition skew

A hot key is a hot **partition**, and no number of consumers helps -
`PartitioningTest#hotKeyMeansHotPartition` puts 50 records on one partition using the key `VIP`.
Watch for keys like a default tenant, `SYSTEM`, a sentinel value, or one celebrity customer. The fix
is a better key - a composite such as `customerId:regionId`, or a deliberate salt where ordering
does not actually matter - never more consumers.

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

## Consumer groups

A **group** is the unit of consumption, and `group.id` is its identity.

```
topic: orders.events.v1  (4 partitions)

  group "projections"  (3 consumers)        group "audit"  (1 consumer)
    c1 ──▶ p0, p3                             c1 ──▶ p0, p1, p2, p3
    c2 ──▶ p1
    c3 ──▶ p2
```

Four rules follow, all pinned in `ConsumerGroupSemanticsTest`:

1. **Each partition goes to exactly one consumer in the group.** Never two - that is what makes a
   group a unit of work division rather than a broadcast.
2. **Groups are independent.** Every group receives every message; reading does not consume.
   Fan-out to a new system is a new `group.id`, not a new topic and not a copy.
3. **Consumers beyond the partition count idle.** Ten consumers on four partitions means six doing
   nothing. **Partitions cap your parallelism**, permanently.
4. **Offsets are stored per `(group, topic, partition)`** in the internal `__consumer_offsets`
   topic. Change the `group.id` and you have no offsets, so `auto.offset.reset` decides - and with
   `earliest` you replay the entire history. That is both a deploy-time foot-gun and a legitimate
   recovery tool.

### Rebalancing

A rebalance reassigns partitions. It is triggered by a consumer joining, leaving cleanly, failing to
heartbeat within `session.timeout.ms`, exceeding `max.poll.interval.ms`, or the topic gaining
partitions.

* **`CooperativeStickyAssignor`** (the modern default) rebalances *incrementally* - consumers keep
  the partitions they are retaining. The older eager assignors stop the world: every consumer gives
  up everything and re-acquires.
* **Static membership** (`group.instance.id`) lets a restarting consumer reclaim its previous
  partitions without triggering a rebalance at all, provided it returns within
  `session.timeout.ms`. This is the setting that stops a rolling deploy of twenty consumers causing
  twenty rebalances.

## Producing and consuming, step by step

Producing, with what can fail at each step:

```
record = (topic, key, value, headers)

producer.send(record)
  │  1. serialize key and value
  │  2. partition = murmur2(key) % partitionCount
  │  3. append to an in-memory batch for that partition
  │  4. ... linger.ms or batch.size reached ...
  │  5. send batch to the partition LEADER
  │  6. leader appends at offset N, waits for in-sync replicas   (acks=all)
  │  7. leader acknowledges
  ▼
future completes -> RecordMetadata{topic, partition, offset: N}

  retry on a retriable error  -> idempotence dedupes by (producerId, sequence)
  process dies at step 3      -> the batch was never sent. NOTHING was published.
```

That last line is the whole argument for the outbox: between "my transaction committed" and "the
broker has the record" there is a gap, and a crash in that gap loses the event silently. Writing the
row first and publishing afterwards closes it.

Consuming, with the crash points marked:

```
while running:
    records = consumer.poll(timeout)       // fetches from the current position
                                           //   position = committed offset, after a restart
    for r in records:
        process(r)                         // <-- A: crash here -> replay (at-least-once)
    consumer.commitSync()                  // <-- B: crash here -> replay of the whole batch
                                           // stores position = last offset + 1
                                           // <-- C: crash here -> no replay, clean resume
```

A and B both replay. That is not a bug to fix; it is the contract, and the reason the consumer in
this repository writes to `processed_message` before acknowledging.

Turn it around and you get the other failure: commit *before* processing (which is what
`enable.auto.commit=true` effectively does on a timer) and a crash at A loses the message
permanently.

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

## Crash and restart, concretely

One partition, records at offsets 0-9. The consumer group has processed through offset 4 and
committed. Remember: **a committed offset is the NEXT offset to read**, so "processed 0-4" means
committed = 5. (`ConsumerGroupSemanticsTest#committedOffsetIsNextToRead` asserts exactly this
off-by-one, because it is the one everybody gets wrong.)

```
partition p0:   [0][1][2][3][4][5][6][7][8][9]
                               ▲              ▲
                     committed = 5      log end = 10
                                        lag = 10 - 5 = 5
```

Now break things:

| What happens | On restart | Why |
| --- | --- | --- |
| Crash after processing 5-7, **before** commit | re-reads **5, 6, 7** | the committed offset is still 5. Duplicates - handle them |
| Crash after committing 8 | re-reads **8, 9** | committed = 8, so 8 onwards is unread |
| Clean shutdown (`close()`) | resumes at committed | the client commits pending offsets on close, if auto-commit is on or you ack first |
| Restart with a **new** `group.id`, `earliest` | re-reads **0-9** | a new group has no offsets. Full replay |
| Restart with a **new** `group.id`, `latest` | reads **nothing** yet | silently skips everything published before it started. Nearly always a bug |
| Down so long that retention deleted 0-5 | `earliest` jumps to the oldest surviving offset | the committed offset is out of range; data loss already happened, at the broker |
| Another consumer joins mid-batch | partitions are revoked and reassigned; the new owner starts from **committed** | the in-flight batch is replayed by whoever gets the partition |

The pattern across every row: **the committed offset is the only thing that survives a restart.**
Not what you processed - what you committed. Those two differ by exactly your window of duplicates.

### What this repository does about it

```java
// OrderEventsConsumer, with the crash window marked
if (processed.existsById(messageId)) { ack.acknowledge(); return; }   // replay -> no-op
handle(record, messageId);                                            // the side effect
processed.save(new ProcessedMessage(messageId, GROUP));               // claim it, same transaction
ack.acknowledge();                                                    // only now commit the offset
```

A crash anywhere above replays the record, and the `existsById` check makes the replay harmless. A
crash between `save` and `acknowledge` also replays - and is still harmless, because the row is
already there. The transaction means the claim and the side effect commit together or not at all.

That is what "design for at-least-once" means in practice: not avoiding duplicates, but making them
cost nothing.

### Diagnosing it in production

```bash
kafka-consumer-groups.sh --bootstrap-server localhost:9092 \
    --describe --group order-service-projections
```

```
TOPIC              PARTITION  CURRENT-OFFSET  LOG-END-OFFSET  LAG   CONSUMER-ID
orders.events.v1   0          15234           15234           0     consumer-1-...
orders.events.v1   1          15180           15180           0     consumer-2-...
orders.events.v1   2          9021            15190           6169  consumer-3-...   <-- stuck
orders.events.v1   3          15201           15201           0     -                <-- no owner
```

Partition 2 is the poison-pill signature: one partition's lag climbing while the rest are at zero.
A missing `CONSUMER-ID` means an unassigned partition - usually fewer consumers than partitions, or
a rebalance in progress. This is also why you alert on **lag per partition**: averaged across the
topic, 6169 on one of four partitions disappears into the noise.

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

Four test classes, in increasing order of how much they start:

| Test | Starts | Pins down |
| --- | --- | --- |
| `ConsumerGroupSemanticsTest` | broker only, no app context | offsets, crash and restart, group fan-out, lag |
| `PartitioningTest` | broker only, no app context | key to partition, spread, hot keys, the re-map on growth |
| `OutboxToKafkaTest` | full app + broker | the outbox reaching Kafka, keys, headers, idempotency |
| `KafkaErrorHandlingTest` | full app + broker | retries, dead-lettering, the partition still flowing |

The first two need no Spring application context at all - just `@SpringJUnitConfig` plus
`@EmbeddedKafka` - which keeps the mechanics visible with no framework in the way.

Three things these tests had to learn, all of them about shared state:

* **A topic is global state.** The first version of `ConsumerGroupSemanticsTest` shared one topic
  across six methods, so every test after the first saw its predecessors' records. Five of six
  failed. Each method now creates its own topic - the literal form of the advice in
  [06-testing](06-testing.md).
* **Do not use `getSingleRecord` on a shared topic.** The H2 database is shared across the test JVM,
  so other classes leave outbox rows that this poll also publishes. Assert on *your* record by key -
  which is what a real consumer does anyway, since it never assumes it is alone on a topic.
* **Drive the poller explicitly** rather than waiting for `@Scheduled`. A test that sleeps until a
  timer fires is slow when it passes and flaky when it fails.

## Operationally, the one metric

**Consumer lag** - `log end offset - committed offset`, per partition. Everything else (throughput,
broker disk, request latency) is diagnosis; lag is the symptom that means customers are affected.

Alert on it **per partition**, not per topic, for the reason visible in the
`kafka-consumer-groups.sh` output above: one stuck partition behind a poison pill averages away to
nothing in a topic-level number. `ConsumerGroupSemanticsTest#lagIsTheDifference` pins the
arithmetic.

Two more worth a dashboard: **rebalance rate** (a healthy group rebalances on deploys and almost
never otherwise) and **dead-letter topic volume**, which should normally be zero and is the first
place to look when consumers appear healthy but data is missing downstream.
