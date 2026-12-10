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