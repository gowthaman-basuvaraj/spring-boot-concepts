# 12. Design patterns refresher

Three parts: the classic patterns (as they actually appear in this repository, not as `Shape` and
`Circle`), the microservices patterns, and the patterns for getting from a monolith to services.

Everything in Part 1 is marked with the file that implements it, and every one of those mappings was
checked against the source rather than recalled. Parts 2 and 3 mark clearly what is **implemented
here** versus **discussed only** — a refresher that blurs the two is how people end up describing
patterns they have never operated.

---

## Part 0: the framing that makes this useful

**Spring is a pattern catalogue.** You are not choosing whether to use these patterns; you are using
roughly twenty of them before you write a line of your own code. The value of knowing their names is
not academic — it is that `@Transactional` not working on a private method stops being a mystery the
moment you know it is implemented with a **proxy**.

Two rules worth holding onto:

1. **A pattern is a response to a force.** If you cannot name the force (this thing changes at a
   different rate / this call fails / these two concepts are being conflated), you are decorating,
   not designing.
2. **Patterns have costs, and the cost is usually indirection.** A `Strategy` with one
   implementation is a worse `if`. Most "over-engineering" is a pattern applied to a force that was
   not there.

---

## Part 1: the classic patterns, in this codebase

| Pattern | Here | What force it answers |
| --- | --- | --- |
| **Strategy** | `messaging/OutboxDestination` (logging vs Kafka), `platform/audit/AuditSink`, `clients/CatalogClient` (5 impls) | the algorithm varies and the caller should not care which |
| **Adapter** | `clients/DeclarativeCatalogClients` (Feign and `@HttpExchange` behind one interface) | two incompatible interfaces must meet; you own neither |
| **Proxy** | `support/extension/TimingBeanPostProcessor`; all of `@Transactional`, `@Cacheable`, `@Async` | add behaviour without touching the target — and the reason self-invocation silently does nothing |
| **Decorator** | `LazyConnectionDataSourceProxy` in `config/DataSourceConfig`, `ContentCachingRequestWrapper` in `web/filter/RequestResponseLoggingFilter` | wrap one object, same interface, extra behaviour |
| **Template Method** | `api/ApiExceptionHandler extends ResponseEntityExceptionHandler`; `web/filter/*` extending `OncePerRequestFilter` | the skeleton is fixed, the steps vary |
| **Template + Callback** | `TransactionTemplate`, `RetryTemplate` in `service/tx/TransactionBoundaryDemoService` | the framework owns setup/teardown, you supply the middle |
| **Observer** | `events/OrderEventListeners` with `@TransactionalEventListener` | one event, N interested parties, publisher unaware of them |
| **Chain of Responsibility** | `web/filter/FilterChainConfig`, the `HandlerExceptionResolver` chain | each handler may deal with it or pass it on |
| **Specification** | `repo/OrderSpecifications` | composable, optional, reusable query predicates |
| **Factory / Abstract Factory** | `HttpServiceProxyFactory` in `config/ClientsConfig`, `ClientHttpRequestFactory`, `BeanFactory` itself | construction is complex or conditional |
| **Builder** | `RestClient.Builder`, `TopicBuilder`, `BeanDefinitionBuilder` in `support/extension/GreeterRegistrar` | many optional parameters; immutable result |
| **Registry** | `CircuitBreakerRegistry` in `support/PaymentGatewayHealthIndicator`, `MeterRegistry` | named instances looked up at runtime |
| **Value Object** | `platform/convert/MaskedValue`, `clients/Product`, every record DTO | identity is the value; immutable; no surprises in a `HashSet` |
| **Null Object** | `messaging/LoggingOutboxDestination` | "do nothing sensible" instead of a null check at every call site |
| **Facade** | `service/OrderService` over inventory + outbox + events | one coherent operation over several collaborators |
| **Repository** | `repo/OrderRepository` and friends | persistence looks like a collection |
| **Unit of Work** | the JPA persistence context inside `@Transactional` | batch the writes, flush once, roll back as a unit |
| **DTO + Mapper** | `api/OrderResponse.from(...)` | decouple the wire contract from the persistence model |
| **Dependency Injection** | constructor injection, everywhere | depend on abstractions; make collaborators testable |
| **Singleton** | Spring's default bean scope | one instance — managed by a container, not a `static` field you cannot replace in a test |

### The four worth more than a table row

**Strategy, done properly.** `OutboxDestination` has two implementations selected by configuration,
and the interface exists for a stated reason: the outbox pattern is broker-agnostic, and the repo
must run with no broker. That is a force. Compare a `Strategy` added because a tutorial said to —
same code, no force, pure indirection.

**Proxy explains half of Spring's surprises.** Once you know that `@Transactional` wraps the bean in
a proxy, three separate mysteries collapse into one fact: self-invocation does nothing, `private`
methods cannot be advised, and `final` classes cannot be CGLIB-proxied.
`support/extension/TimingBeanPostProcessor` is forty lines of exactly this mechanism, so you can see
it rather than take it on faith.

**Null Object beats a boolean flag.** `LoggingOutboxDestination` means `OutboxPublisher` has no
`if (kafkaEnabled)` branch anywhere. The condition lives once, in configuration.

**Value Object is the cheapest correctness win available.** `MaskedValue` cannot leak into a log,
because `toString()` physically cannot produce the secret. That is a class of bug deleted by a type
rather than by a review checklist.

---

## Part 2: microservices patterns

Marked **[here]** if this repository implements it and **[discussed]** if it does not. The
distinction matters in an interview: describing the operational pain of a pattern you have run is
very different from reciting its diagram.

### Decomposition

| Pattern | | Notes |
| --- | --- | --- |
| Decompose by business capability | [discussed] | split along what the business *does*, not along nouns. See the bounded-context material: Customer/Card/Transaction/Notification are entities, not capabilities |
| Decompose by subdomain (DDD) | [discussed] | bounded contexts; core vs supporting vs generic decides where your best people go |
| Modular monolith first | [discussed] | the default for a new system. Module boundaries are free to move; service boundaries are not |
| Sidecar / Ambassador | [discussed] | cross-cutting concerns out of the process — service mesh territory |

### Data

| Pattern | | Notes |
| --- | --- | --- |
| Database per service | [discussed] | the actual dividing line. Two services sharing tables are one service with two deployments |
| **Transactional outbox** | **[here]** | `domain/OutboxMessage` + `service/OutboxPublisher`. The answer to "atomically commit and publish" — because there isn't one |
| **Idempotent receiver** | **[here]** | `domain/ProcessedMessage`, PK = message id. The mandatory other half of at-least-once |
| Change Data Capture | [discussed] | Debezium reading the WAL instead of a poller. Less application code, more infrastructure, and your schema becomes your event contract |
| Saga | [discussed] | a sequence of local transactions with compensations, because there is no distributed rollback. **Orchestration** (one coordinator; easier to reason about and debug) vs **choreography** (events only; looser but the flow exists nowhere you can read it) |
| CQRS | **[partly here]** | `service/OrderService` writes, `service/OrderQueryService` reads with its own `readOnly` transaction and replica routing. Full CQRS adds a separately-stored read model |
| Event sourcing | [discussed] | store the events, derive state. Powerful and expensive; needs versioning and replay tooling from day one. Do not adopt it *because* you adopted CQRS |
| API composition vs read model | [discussed] | for a query spanning services: fan out and join in memory (simple, N calls, partial-failure semantics) or maintain a projection (fast, eventually consistent) |

### Communication

| Pattern | | Notes |
| --- | --- | --- |
| **Sync request/response** | **[here]** | `RestClient` and four other styles in `clients/`; see [08-http-clients](08-http-clients.md) |
| **Async messaging** | **[here]** | Kafka, keyed by aggregate id; see [11-kafka](11-kafka.md) |
| **Anti-corruption layer** | **[here-ish]** | the ISO 8583 example in the card-platform discussion; in code, the `clients/CatalogClient` interface keeps Feign's and WebClient's exception types out of the domain |
| **Dead letter channel** | **[here]** | `config/KafkaConfig` — explicit destination, because the default suffix is not stable |
| API Gateway / BFF | [discussed] | one entry point; per-client shaping. Do not let it become a monolith with a new name |
| Service discovery | [partly here] | `@FeignClient(name = "catalog")` is discovery-shaped, pinned with `url=` because there is no registry here |
| Competing consumers | **[here]** | `@KafkaListener(concurrency = ...)` — capped by partition count, not by what you ask for |
| Claim check | [discussed] | large payloads go to object storage; the message carries a pointer |

### Reliability

| Pattern | | Notes |
| --- | --- | --- |
| **Timeout** | **[here]** | `config/ClientsConfig` — and the five different places each client style hides it |
| **Retry with backoff + jitter** | **[here]** | `payments/PaymentGatewayCaller`; retry at exactly one layer |
| **Circuit breaker** | **[here]** | `payments/PaymentGatewayClient`; `ignore-exceptions` so business failures do not open it |
| **Bulkhead** | **[here]** | cap concurrency per dependency, so one slow dependency stays one problem |
| Rate limiter | [discussed] | resilience4j `@RateLimiter`; protect the callee and yourself |
| Fail fast / load shedding | [discussed] | shed load at the edge; a queue is not capacity |

### Observability and operations

| Pattern | | Notes |
| --- | --- | --- |
| **Correlation ID** | **[here]** | `platform/correlation/CorrelationIdFilter` — MDC, response header, outbound propagation, error bodies |
| **Health check API** | **[here]** | `support/PaymentGatewayHealthIndicator` — reports the breaker, never calls the dependency |
| **Externalized configuration** | **[here]** | `@ConfigurationProperties` + profiles; secrets from the environment |
| Distributed tracing | [partly here] | `@Observed` produces a span when a tracer is configured; no exporter wired |
| Log aggregation | [discussed] | structured JSON logging is one property in Boot 3.4+ |
| Service template / starter | **[here]** | `platform-starter` is this pattern — cross-cutting concerns shipped once |

---

## Part 3: monolith to microservices

All **[discussed]** — this repository is a modular monolith plus a starter, which is deliberately
where most systems should stop.

### The decision first

Before any pattern: **what problem are you solving?** The honest answers are usually
*independent deployability* (teams blocking each other on releases), *independent scaling* (one
component needs 20 instances and the rest need 2), or *team autonomy* (Conway's law, in the
direction nobody chose).

If the answer is "microservices are best practice", stop. You will trade compile-time coupling you
can see for runtime coupling you cannot, and inherit distributed transactions, partial failure,
versioned contracts and a tracing bill. A modular monolith gets you most of the structure for none
of that.

### Strangler Fig — the only safe shape

Named for the vine that grows around a tree until the tree is gone.

```
          ┌──────────────┐
client ──▶│ facade/proxy │──▶ MONOLITH        (step 0: insert the seam, change nothing)
          └──────────────┘

          ┌──────────────┐──▶ new service     (step n: route one capability out)
client ──▶│ facade/proxy │
          └──────────────┘──▶ MONOLITH        (everything else untouched)
```

The properties that matter: **incremental** (one capability at a time), **reversible** (routing is a
config change, so a bad extraction is a rollback not an outage), and **always shippable** (no
big-bang cutover weekend).

The seam is usually HTTP routing at a gateway, but it can be a facade class inside the monolith —
which is the cheapest place to start, because it needs no infrastructure.

### The sequence that works

1. **Find the seam.** A bounded context with few, coarse, read-mostly dependencies on the rest.
2. **Hide it behind an abstraction** *inside the monolith first* — **Branch by Abstraction**. Both
   implementations exist behind one interface, and you flip with a flag.
3. **Extract the code, keep the database.** Two deployables, one schema. Ugly, and a legitimate
   intermediate state.
4. **Split the data last, and expect it to be the hard part.** Specific sub-patterns:
   - **Database view** — the new service reads a view the monolith owns.
   - **Database wrapping service** — the monolith's data gets its own service in front of it.
   - **Split table** — one table serving two contexts becomes two tables.
   - **Move foreign key to code** — a join becomes an API call, and you accept that the referential
     integrity the database gave you free is now your problem.
5. **Keep them in sync while both exist** — Change Data Capture or events, in one direction only.
   Bidirectional sync is a distributed system you did not mean to build.
6. **Verify before you trust** — **Parallel run**: both implementations execute, only one answer is
   returned, and you compare the other. The only way to find out your reimplementation disagrees
   about an edge case before customers do.
7. **Cut over with a toggle**, canary or dark launch. Then **delete the old path** — an extraction
   that leaves dead code behind has doubled your maintenance, not reduced it.

### Supporting patterns

| Pattern | What it does |
| --- | --- |
| **Branch by Abstraction** | both implementations behind one interface; flip with a flag. Lets you merge to trunk daily during a long migration |
| **Anti-corruption layer** | the new service does not inherit the monolith's model. Translate at the boundary or you have extracted the mess |
| **Event interception** | capture the monolith's writes as events so new services can subscribe without the monolith knowing |
| **Parallel run** | run both, compare, return one. Catches behavioural drift |
| **Dark launching / canary** | real traffic, no user impact, then a slice of users |
| **Tracer bullet** | extract one thin vertical slice end to end *first*, to find out what your deployment and observability story is actually missing |
| **Asset capture** | the new service takes ownership of its data; the monolith's copy becomes read-only, then goes |

### The failure modes

| Failure | What it looks like |
| --- | --- |
| **Distributed monolith** | services that must deploy together; one user action fans out to six synchronous calls. The coupling of a monolith with the latency and failure modes of a network — strictly worse than what you had |
| **Shared database** | the step you never finished. Two services writing the same tables are one service |
| **Entity services** | `CustomerService`, `OrderService`, `ProductService` — nouns, not capabilities. Every operation needs three of them |
| **Nano-services** | so fine-grained that the logic lives in the call graph and nobody can read the flow |
| **No seam first** | extracting before inserting the facade, so there is no rollback |
| **Big-bang rewrite** | an 18-month branch and a cutover weekend |
| **Migration without team change** | services split, one team still owns all of them, so nothing was decoupled except the deployment |

---

## When *not* to use a pattern

| Smell | Likely reality |
| --- | --- |
| A `Strategy` with one implementation | an `if`, with extra files |
| An interface per class, by reflex | ceremony; extract one when a second implementation or a test seam exists |
| A `Factory` wrapping `new` | `new` was fine |
| Event sourcing because CQRS | two large commitments, one decision |
| A saga for two steps in one database | `@Transactional` |
| Microservices for a five-person team | a modular monolith and your weekends back |

The common thread: **every pattern spends clarity to buy flexibility.** Spend it where change is
actually arriving.

## Where to read more

The microservices and migration material here compresses two books worth reading properly: Chris
Richardson's *Microservices Patterns* (the catalogue, with the data patterns done carefully) and Sam
Newman's *Monolith to Microservices* (the migration patterns, including the database-splitting ones
most sources skip). For the classics, Gamma et al. remains correct and almost unreadable — Freeman
and Robson's *Head First Design Patterns* teaches the same material far faster.
