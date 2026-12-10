-- use sequential, avoid error "The index name ... on a shard is too long and could lead to deadlocks when executed ..."
set local citus.multi_shard_modify_mode to 'sequential';

-- The as-of queries filter by the distribution column and the id, then overlap the timestamp range. A gist index that
-- leads with the ids supports that, unlike the previous one on the timestamp range alone.
drop index if exists clpr_channel_history__timestamp_range;
create index if not exists clpr_channel_history__channel_id_timestamp_range
    on clpr_channel_history using gist (channel_id, timestamp_range);

drop index if exists clpr_connector_history__timestamp_range;
create index if not exists clpr_connector_history__channel_connector_timestamp_range
    on clpr_connector_history using gist (channel_id, connector_id, timestamp_range);

-- A unique key on a distributed partitioned table must include the distribution column and the partition key, and
-- record files are never replayed, so use a plain index for reads by channel and message id
create index if not exists clpr_message__channel_id_message_id
    on clpr_message (channel_id, message_id);

-- Partial index: only DATA messages have a non-null connector_id
create index if not exists clpr_message__channel_id_connector_id_message_id
    on clpr_message (channel_id, connector_id, message_id)
    where connector_id is not null;

-- Per channel, connector and clpr_message partition, the message id span, count and timestamp span, so readers can
-- prune partitions up front. A whole channel has an empty connector_id. The updated columns aren't indexed and the
-- fill factor leaves room, so the frequent upserts can be heap only tuple (HOT) updates.
create table if not exists clpr_message_lookup
(
    first_message_id bigint    not null,
    last_message_id  bigint    not null,
    message_count    bigint    not null,
    timestamp_range  int8range not null,
    channel_id       bytea     not null,
    connector_id     bytea     not null,
    partition        text      not null,

    primary key (channel_id, connector_id, partition)
) with (fillfactor = 70);

create index if not exists clpr_message_lookup__channel_id_first_message_id
    on clpr_message_lookup (channel_id, connector_id, first_message_id);

select create_distributed_table('clpr_message_lookup', 'channel_id', colocate_with => 'clpr_message');

drop index if exists clpr_message__channel_id_timestamp;
drop index if exists clpr_message__connector_id;
