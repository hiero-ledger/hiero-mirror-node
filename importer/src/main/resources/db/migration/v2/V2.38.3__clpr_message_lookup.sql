-- Create the index first, Citus rejects creating it after parallel multi-shard DDL in the same transaction with error
-- "The index name ... on a shard is too long and could lead to deadlocks when executed in a transaction block after a
-- parallel query"
-- Partial index: only DATA messages have a non-null connector_id
create index if not exists clpr_message__channel_id_connector_id_message_id
    on clpr_message (channel_id, connector_id, message_id)
    where connector_id is not null;

-- Message ids are unique and increasing per channel, so messages are read by (channel_id, message_id). The lookup
-- holds, per channel and clpr_message partition, the message id and consensus timestamp span, so readers can prune
-- partitions up front since the id carries no partition key.
create table if not exists clpr_message_lookup
(
    channel_id       bytea     not null,
    message_id_range int8range not null,
    partition        text      not null,
    timestamp_range  int8range not null,

    primary key (channel_id, partition)
);

select create_distributed_table('clpr_message_lookup', 'channel_id', colocate_with => 'clpr_message');

drop index if exists clpr_message__channel_id_timestamp;
drop index if exists clpr_message__connector_id;

-- A key on a distributed partitioned table must include the distribution column and the partition key. Its leading
-- columns also serve reads by channel and message id, so no separate index is needed.
alter table if exists clpr_message
    add primary key (channel_id, message_id, consensus_timestamp);
