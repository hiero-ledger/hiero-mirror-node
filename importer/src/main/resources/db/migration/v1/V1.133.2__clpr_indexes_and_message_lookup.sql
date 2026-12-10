-- The as-of queries filter by the distribution column and the id, then overlap the timestamp range. A gist index that
-- leads with the ids supports that, unlike the previous one on the timestamp range alone.
drop index if exists clpr_channel_history__timestamp_range;
create index if not exists clpr_channel_history__channel_id_timestamp_range
    on clpr_channel_history using gist (channel_id, timestamp_range);

drop index if exists clpr_connector_history__timestamp_range;
create index if not exists clpr_connector_history__channel_connector_timestamp_range
    on clpr_connector_history using gist (channel_id, connector_id, timestamp_range);

-- Message ids are unique and increasing per channel, so messages are read by (channel_id, message_id). The lookup
-- holds, per channel and clpr_message partition, the message id and consensus timestamp span, so readers can prune
-- partitions up front since the id carries no partition key.
create table if not exists clpr_message_lookup
(
    message_id_range int8range not null,
    timestamp_range  int8range not null,
    channel_id       bytea     not null,
    partition        text      not null,

    primary key (channel_id, partition)
    );

-- Readers look up the partitions holding a channel's message id, like topic_message_lookup does for a topic's sequence
-- number
create index if not exists clpr_message_lookup__channel_id_message_id_range
    on clpr_message_lookup using gist (channel_id, message_id_range);

drop index if exists clpr_message__channel_id_timestamp;
drop index if exists clpr_message__connector_id;

-- A unique key on a partitioned table must include the partition key, and record files are never replayed, so use a
-- plain index for reads by channel and message id
create index if not exists clpr_message__channel_id_message_id
    on clpr_message (channel_id, message_id);

-- Partial index: only DATA messages have a non-null connector_id
create index if not exists clpr_message__channel_id_connector_id_message_id
    on clpr_message (channel_id, connector_id, message_id)
    where connector_id is not null;