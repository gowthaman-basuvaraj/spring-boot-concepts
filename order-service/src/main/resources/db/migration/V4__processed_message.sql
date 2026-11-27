-- ============================================================================================
-- V4: consumer-side idempotency.
--
-- Kafka delivers at least once. A consumer that is not idempotent will, eventually and under
-- load, process the same message twice - most often after a rebalance that happens between
-- processing a batch and committing its offsets.
--
-- The message id is the PRIMARY KEY so the DATABASE enforces exactly-once effects: a replay
-- fails the insert instead of running the side effect again. Application-level "select then
-- insert" logic races with itself across concurrent consumers; a primary key does not.
--
-- The consumer group is stored because two different groups legitimately process the same
-- message, and only a replay *within* a group is a duplicate.
-- ============================================================================================

create table processed_message (
    message_id     varchar(100) primary key,
    consumer_group varchar(100) not null,
    processed_at   timestamp(6) with time zone not null
);

-- The retention job queries by age. Without this index that job table-scans, which is how a
-- cleanup task becomes the thing that takes the database down.
create index idx_processed_message_processed_at on processed_message (processed_at);
