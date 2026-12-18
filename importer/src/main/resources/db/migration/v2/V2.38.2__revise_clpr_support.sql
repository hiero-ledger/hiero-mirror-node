-- Revises the HIP-1535 CLPR schema added by V2.37.0, via drop/recreate. No CLPR data is preserved across this revision.
-- The temp tables are dropped first since their columns depend on the enum types dropped below.

drop table if exists ${tempSchema}.clpr_channel_pending_commitment_temp;
drop table if exists ${tempSchema}.clpr_channel_temp;
drop table if exists ${tempSchema}.clpr_connector_temp;

create or replace procedure create_distributed_table_if_not_exists(name text, distribution_column text, colocate_table text) as
$$
begin
  if exists(select 1 from citus_tables where table_name = name::regclass) then
    return;
  end if;

  perform create_distributed_table(name, distribution_column, colocate_with => colocate_table);
end;
$$ language plpgsql;

drop table if exists clpr_channel_pending_commitment_history;
drop table if exists clpr_channel_pending_commitment;
drop type if exists clpr_pending_commitment_status;

drop table if exists clpr_channel_history;
drop table if exists clpr_channel;

drop table if exists clpr_connector_history;
drop table if exists clpr_connector;
drop type if exists clpr_connector_status;

drop table if exists clpr_ledger_configuration;

create table if not exists clpr_channel
(
    acked_message_id                  bigint                not null default 0,
    created_timestamp                 bigint                not null,
    endpoint_manifest_proof_timestamp bigint,
    endpoint_manifest_version         bigint                not null default 0,
    last_config_timestamp             bigint,
    next_message_id                   bigint                not null default 1,
    peer_config_timestamp             bigint,
    peer_max_gas_per_message          bigint,
    peer_max_local_endpoints          bigint,
    peer_max_message_payload_bytes    bigint,
    peer_max_messages_per_bundle      bigint,
    peer_max_peer_endpoints           bigint,
    peer_max_queue_depth              bigint,
    peer_max_sync_bytes               bigint,
    received_message_id               bigint                not null default 0,
    verifier_contract_id              bigint                not null,
    timestamp_range                   int8range             not null,
    channel_context                   bytea                 not null,
    channel_id                        bytea                 not null,
    chain_id                          varchar               not null,
    config_proof_bytes                bytea                 not null,
    endpoint_manifest                 jsonb                 not null,
    endpoint_manifest_proof_bytes     bytea                 not null,
    peer_verifier                     bytea                 not null,
    received_running_hash             bytea                 not null,
    salt                              bytea                 not null,
    sent_running_hash                 bytea                 not null,
    trust_anchor                      bytea                 not null,
    trust_anchor_id                   bytea                 not null,
    verifier_fingerprint              bytea                 not null,
    -- Raw com.hederahashgraph.api.proto.java.ClprChannelStatus wire number (0=PENDING, 1=ACTIVE, 2=PAUSED,
    -- 3=CLOSING, 4=DRAINED, 5=CLOSED, or an unrecognized number for a newer value) -- stored as-is rather than a
    -- native enum so an unrecognized value from a newer consensus node isn't lost. Keep the narrow columns
    -- last to avoid alignment padding in front of the wider columns above.
    status                            smallint              not null default 1,
    peer_manifest_recovered           boolean               not null default false,

    primary key (channel_id)
);

create index if not exists clpr_channel__created_timestamp
    on clpr_channel (created_timestamp);

create index if not exists clpr_channel__status
    on clpr_channel (status, created_timestamp);

create table if not exists clpr_channel_history
(
    like clpr_channel including defaults
);

create index if not exists clpr_channel_history__timestamp_range
    on clpr_channel_history using gist (timestamp_range);

call create_distributed_table_if_not_exists('clpr_channel', 'channel_id', 'clpr_message');
call create_distributed_table_if_not_exists('clpr_channel_history', 'channel_id', 'clpr_channel');

create table if not exists clpr_connector
(
    connector_contract_id    bigint                  not null,
    created_timestamp        bigint                  not null,
    in_flight_message_count  bigint                  not null default 0,
    locked_stake             bigint                  not null default 0,
    slash_count              bigint                  not null default 0,
    stake_recipient_id       bigint,
    timestamp_range          int8range               not null,
    admin_key                bytea                   not null,
    channel_id               bytea                   not null,
    connector_id             bytea                   not null,
    identity_key             bytea                   not null,
    salt                     bytea                   not null,
    deleted                  boolean                 not null default false,

    primary key (channel_id, connector_id)
);

create index if not exists clpr_connector__channel_id_created_timestamp
    on clpr_connector (channel_id, created_timestamp);

create table if not exists clpr_connector_history
(
    like clpr_connector including defaults
);

create index if not exists clpr_connector_history__timestamp_range
    on clpr_connector_history using gist (timestamp_range);

call create_distributed_table_if_not_exists('clpr_connector', 'channel_id', 'clpr_channel');
call create_distributed_table_if_not_exists('clpr_connector_history', 'channel_id', 'clpr_connector');

create table if not exists clpr_ledger_configuration
(
    -- Source configuration timestamp (not the consensus timestamp of the externalizing transaction).
    configuration_timestamp     bigint      not null,
    consensus_timestamp         bigint      not null,
    max_gas_per_message         bigint,
    max_local_endpoints         bigint,
    max_message_payload_bytes   bigint,
    max_messages_per_bundle     bigint,
    max_peer_endpoints          bigint,
    max_queue_depth             bigint,
    max_sync_bytes              bigint,
    protocol_version            bigint      not null,
    chain_id                    varchar     not null,
    initial_trust_anchor        bytea       not null,
    initial_trust_anchor_id     bytea       not null,
    service_address             bytea       not null,

    primary key (consensus_timestamp)
);

drop procedure create_distributed_table_if_not_exists(text, text, text);
