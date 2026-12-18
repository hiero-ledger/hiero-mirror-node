# HIP-1535 CLPR Mirror Node Support - Design Document

## Overview

This document describes CLPR ("Clipper") support in the Hiero mirror node per
[HIP-1535](https://github.com/hiero-ledger/hiero-improvement-proposals/blob/main/HIP/hip-1535.md). The mirror node
ingests, stores and serves CLPR on-ledger state: Channels, Connectors, the message queue, ledger configuration and the
endpoint manifest.

## Goals

- Persist state from all CLPR transaction types.
- Track Channel and Connector state with history.
- Store the message queue (Data/Response/Control) append-only.
- Expose CLPR state through `rest-java` read APIs.
- Store protocol enums as raw wire numbers.

## Non-Goals

- Verifying proofs, bundle payloads or trust anchors.
- Acting as a CLPR endpoint or relaying bundles.
- Hiero-internal node-to-node transactions (`ClprEndpointPublication`, `ClprEvictPeerEndpoint`): not persisted.
- Decoding payloads (`message_data`, `message_reply_data`, proofs): stored as opaque bytes.
- Rosetta, gRPC, GraphQL and web3 support.
- Message redaction (`ClprRedactMessage`).

## Architecture

1. **Transaction types** (`TransactionType`, keyed by `TransactionBody` field number): `CLPRUPDATELEDGERCONFIGURATION`
   (82), `CLPRDELETECHANNEL` (85), `CLPRSUBMITBUNDLE` (86), `CLPRCREATECONNECTOR` (88), `CLPRDELETECONNECTOR` (89),
   `CLPRENDPOINTPUBLICATION` (91), `CLPRMAINTENANCE` (92), `CLPREVICTPEERENDPOINT` (93), `CLPRCREATECHANNEL` (94).
2. **`ClprContext`** (`common/.../domain/transaction/ClprContext.java`) carries CLPR state changes on the `RecordItem`:

   | Field                                                         | Content                                          |
   | ------------------------------------------------------------- | ------------------------------------------------ |
   | `clprChannels`                                                | Channel map updates                              |
   | `clprConnectors`                                              | Connector map updates                            |
   | `clprConnectorsRemoved`                                       | Connector keys removed from state (slashing ban) |
   | `clprMessages`                                                | Message queue entries                            |
   | `clprEndpointManifestUpdate`, `clprLedgerConfigurationUpdate` | Singleton state changes (full or partial)        |

3. **Transformers** (block stream only): for every successful non-nested transaction with CLPR state changes,
   `AbstractBlockTransactionTransformer` populates `clprChannels`, `clprConnectors`, `clprConnectorsRemoved` and
   `clprMessages`. `ClprCreateChannelTransformer` and `ClprDeleteChannelTransformer`
   (via `AbstractClprChannelTransformer`) set the channel, `ClprCreateConnectorTransformer` the connector,
   `ClprUpdateLedgerConfigurationTransformer` and `ClprMaintenanceTransformer` the singleton updates.
4. **`ClprStateChangeHandler.process()`** runs from `EntityRecordItemListener` for every successful transaction when
   `persist.clpr` is enabled. It persists all CLPR state changes on the `RecordItem`: `ClprSubmitBundle`,
   `ClprUpdateLedgerConfiguration`, `ClprMaintenance` singletons and `sendMessage` system-contract calls inside
   `ContractCall`/`EthereumTransaction`. `CLPRCREATECHANNEL`, `CLPRDELETECHANNEL`, `CLPRCREATECONNECTOR` and
   `CLPRDELETECONNECTOR` are skipped; their own handlers write the channel/connector.
5. **Partial updates.** Channel and Connector partial updates write only the present fields. Singleton partial updates
   are merged with the last full value held in one-entry Caffeine caches (`ClprLedgerConfigurationService`,
   `ClprEndpointManifestService`; `hiero.mirror.importer.cache.clprLedgerConfiguration`/`clprEndpointManifest`). A
   missing baseline is a recoverable error.
6. Fields present on both a state change and the transaction body are read from the state change.

## Transaction Inventory

| `TransactionType`                                  | Handling                                                                                                                                                                                                                |
| -------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `CLPRCREATECHANNEL`                                | `ClprCreateChannelTransactionHandler`. Entity is `verifier_contract`. Inserts `clpr_channel` from `clpr_channel_value` plus body fields `config_proof_bytes`, `endpoint_manifest_proof_bytes`, `peer_verifier`, `salt`. |
| `CLPRDELETECHANNEL`                                | `ClprDeleteChannelTransactionHandler`. Patches the channel from `clpr_channel_value` and historizes.                                                                                                                    |
| `CLPRSUBMITBUNDLE`                                 | `ClprStateChangeHandler`. Inserts `clpr_message` rows, patches the channel and connectors (`in_flight_message_count`, `slash_count`, `locked_stake`), sets `deleted = true` on banned connectors.                       |
| `CLPRCREATECONNECTOR`                              | `ClprCreateConnectorTransactionHandler`. Entity is `connector_contract`. Inserts `clpr_connector` from the body.                                                                                                        |
| `CLPRDELETECONNECTOR`                              | `ClprDeleteConnectorTransactionHandler`. Sets `deleted = true` and `stake_recipient_id` from the body.                                                                                                                  |
| `CLPRUPDATELEDGERCONFIGURATION`                    | `ClprStateChangeHandler`. Inserts a `clpr_ledger_configuration` row.                                                                                                                                                    |
| `CLPRMAINTENANCE`                                  | `ClprMaintenanceTransactionHandler` inserts `clpr_maintenance` (`reason`). `ClprStateChangeHandler` inserts a `clpr_ledger_configuration` and/or `clpr_endpoint_manifest` row for each singleton present.               |
| `CLPRENDPOINTPUBLICATION`, `CLPREVICTPEERENDPOINT` | Not persisted.                                                                                                                                                                                                          |
| `sendMessage` (CLPR system contract call)          | `ClprStateChangeHandler` persists the outbound Data message, Channel counters and Connector `in_flight_message_count` from the enclosing transaction's state changes.                                                   |

A reply confirming this ledger's own outbound Data produces no row. `connector_id` is `null` on Response and Control
rows.

## Database Schema Design

Migrations: `v1` `V1.132.0__add_clpr_support.sql`, `V1.133.2__revise_clpr_support.sql`,
`V1.134.0__clpr_message_lookup.sql`; `v2` `V2.37.0`, `V2.38.2`, `V2.39.0`.

- Channel and Connector: current + history tables.
- Ledger configuration, endpoint manifest, maintenance: append-only, keyed by `consensus_timestamp`.
- Message queue: append-only, time-partitioned.
- Enums are `smallint` proto wire numbers: `clpr_channel.status` (0=PENDING, 1=ACTIVE, 2=PAUSED, 3=CLOSING,
  4=DRAINED, 5=CLOSED), `clpr_message.message_type` (1=MESSAGE, 2=MESSAGE_REPLY, 3=CONTROL),
  `clpr_message.reply_status`, `clpr_maintenance.reason`.

### 1. Channel Tables

```sql
create table if not exists clpr_channel
(
    acked_message_id                  bigint     not null default 0,
    created_timestamp                 bigint     not null,
    endpoint_manifest_proof_timestamp bigint,
    endpoint_manifest_version         bigint     not null default 0,
    last_config_timestamp             bigint,
    next_message_id                   bigint     not null default 1,
    peer_config_timestamp             bigint,
    peer_max_gas_per_message          bigint,
    peer_max_local_endpoints          bigint,
    peer_max_message_payload_bytes    bigint,
    peer_max_messages_per_bundle      bigint,
    peer_max_peer_endpoints           bigint,
    peer_max_queue_depth              bigint,
    peer_max_sync_bytes               bigint,
    received_message_id               bigint     not null default 0,
    verifier_contract_id              bigint     not null,
    timestamp_range                   int8range  not null,
    channel_context                   bytea      not null,
    channel_id                        bytea      not null,
    chain_id                          varchar    not null,
    config_proof_bytes                bytea      not null,
    endpoint_manifest                 jsonb      not null,
    endpoint_manifest_proof_bytes     bytea      not null,
    peer_verifier                     bytea      not null,
    received_running_hash             bytea      not null,
    salt                              bytea      not null,
    sent_running_hash                 bytea      not null,
    trust_anchor                      bytea      not null,
    trust_anchor_id                   bytea      not null,
    verifier_fingerprint              bytea      not null,
    status                            smallint   not null default 1,
    peer_manifest_recovered           boolean    not null default false,

    primary key (channel_id)
);

create index if not exists clpr_channel__created_timestamp on clpr_channel (created_timestamp);
create index if not exists clpr_channel__status on clpr_channel (status, created_timestamp);

create table if not exists clpr_channel_history (like clpr_channel including defaults);

create index if not exists clpr_channel_history__channel_id_timestamp_range
    on clpr_channel_history using gist (channel_id, timestamp_range);
```

`AbstractClprChannel` is `@Upsertable(history = true, skipPartialUpdate = true)`. `chain_id`, `channel_context`,
`config_proof_bytes`, `created_timestamp`, `endpoint_manifest_proof_bytes`, `peer_verifier`, `salt`,
`verifier_contract_id` and `verifier_fingerprint` are `@InsertOnlyProperty`.

**Field sources:** `clpr_channel_value` state change, except `config_proof_bytes`, `endpoint_manifest_proof_bytes`,
`peer_verifier`, `salt` (`ClprCreateChannel` body), `created_timestamp` (consensus timestamp) and
`verifier_contract_id` (`verifier_contract`).

**Historization.** `timestamp_range` is set when the update is a full state change, or a partial one touching a field
other than the counters (`next_message_id`, `acked_message_id`, `sent_running_hash`, `received_message_id`,
`received_running_hash`). Counter-only updates patch the current row only.
`SqlEntityListener.mergeClprChannel` merges same-block-file updates.

### 2. Connector Tables

```sql
create table if not exists clpr_connector
(
    connector_contract_id    bigint    not null,
    created_timestamp        bigint    not null,
    in_flight_message_count  bigint    not null default 0,
    locked_stake             bigint    not null default 0,
    slash_count              bigint    not null default 0,
    stake_recipient_id       bigint,
    timestamp_range          int8range not null,
    admin_key                bytea     not null,
    channel_id               bytea     not null,
    connector_id             bytea     not null,
    identity_key             bytea     not null,
    salt                     bytea     not null,
    deleted                  boolean   not null default false,

    primary key (channel_id, connector_id)
);

create index if not exists clpr_connector__channel_id_created_timestamp
    on clpr_connector (channel_id, created_timestamp);

create table if not exists clpr_connector_history (like clpr_connector including defaults);

create index if not exists clpr_connector_history__channel_connector_timestamp_range
    on clpr_connector_history using gist (channel_id, connector_id, timestamp_range);
```

`ClprCreateConnector` writes all insert-only fields (`admin_key`, `connector_contract_id`, `created_timestamp`,
`identity_key`, `salt`) and `locked_stake` from the body. `ClprStateChangeHandler` patches `connector_contract_id`,
`admin_key`, `locked_stake`, `slash_count` and `in_flight_message_count` from `clpr_connector_value`.
`ClprDeleteConnector` sets `deleted` and `stake_recipient_id`; a ban sets `deleted` only.

**Historization.** A full update, or a partial one touching `connector_contract`, `admin_key`, `locked_stake` or
`slash_count`, sets `timestamp_range`. `in_flight_message_count`-only updates don't. A ban always historizes.

### 3. Ledger Configuration, Endpoint Manifest and Maintenance

```sql
create table if not exists clpr_ledger_configuration
(
    configuration_timestamp     bigint   not null,
    consensus_timestamp         bigint   not null,
    max_gas_per_message         bigint,
    max_local_endpoints         bigint,
    max_message_payload_bytes   bigint,
    max_messages_per_bundle     bigint,
    max_peer_endpoints          bigint,
    max_queue_depth             bigint,
    max_sync_bytes              bigint,
    protocol_version            bigint   not null,
    chain_id                    varchar  not null,
    initial_trust_anchor        bytea    not null,
    initial_trust_anchor_id     bytea    not null,
    service_address             bytea    not null,

    primary key (consensus_timestamp)
);

create table if not exists clpr_endpoint_manifest
(
    consensus_timestamp   bigint  not null,
    version               bigint  not null,
    endpoints             jsonb   not null,
    service_address       bytea   not null,

    primary key (consensus_timestamp)
);

create table if not exists clpr_maintenance
(
    consensus_timestamp   bigint    not null,
    reason                smallint  not null,

    primary key (consensus_timestamp)
);
```

All three are plain, undistributed tables. `configuration_timestamp` is the timestamp inside the consensus node
configuration. Each row is complete; partial updates are merged with the cached baseline.

### 4. Message Queue (Append-Only)

`clpr_message` is partitioned by `consensus_timestamp` in `v1` and `v2`, has no primary key, and uses plain indexes.

```sql
create table if not exists clpr_message
(
    consensus_timestamp    bigint    not null,
    message_id             bigint    not null,
    reply_to_message_id    bigint,
    channel_id             bytea     not null,
    connector_id           bytea,
    control_message        jsonb,
    message_data           bytea,
    running_hash           bytea     not null,
    sender                 bytea,
    target_application     bytea,
    message_type           smallint  not null,
    reply_status           smallint
) partition by range (consensus_timestamp);

create index if not exists clpr_message__channel_id_message_id
    on clpr_message (channel_id, message_id);

create index if not exists clpr_message__channel_id_connector_id_message_id
    on clpr_message (channel_id, connector_id, message_id)
    where connector_id is not null;

create table if not exists clpr_message_lookup
(
    first_message_id bigint    not null,
    last_message_id  bigint    not null,
    message_count    bigint    not null,
    timestamp_range  int8range not null,
    channel_id       bytea     not null,
    connector_id     bytea     not null, -- empty for the row of a whole channel
    partition        text      not null,

    primary key (channel_id, connector_id, partition)
) with (fillfactor = 70);

create index if not exists clpr_message_lookup__first_message_id
    on clpr_message_lookup (channel_id, connector_id, first_message_id);
```

- **Partitions.** `v1`: the migration creates initial partitions with a temporary `partition_clpr_message()`
  procedure; ongoing partitions come from `call create_time_partition_for_table('clpr_message', 6000000)` in
  `R__time_partition_maintenance.sql`. `v2`: `create_time_partitions`; vacuum settings in
  `R__autovacuum_insert_only_tables.sql`.
- **`clpr_message_lookup`** holds the first/last message id, message count and timestamp span per channel, connector
  and partition. Every message updates its channel's row; a Data message also updates its connector's row.
  `ClprMessageLookupEntityListener` maintains it when `persist.clpr` is enabled.
- **`message_data`** is `ClprMessage.message_data` for Data rows and `ClprMessageReply.message_reply_data` for Response
  rows. `control_message` is set for Control rows. An unrecognized payload variant is stored with its raw field number
  as `message_type` and raises a recoverable error.

| Field                                 | Source                                                              |
| ------------------------------------- | ------------------------------------------------------------------- |
| `channel_id`, `message_id`            | `ClprMessageKey`                                                    |
| `consensus_timestamp`                 | Consensus timestamp                                                 |
| `running_hash`                        | `ClprMessageValue.running_hash_after_processing`                    |
| `message_type`                        | Payload oneof field number                                          |
| `connector_id`                        | `ClprMessage.connector_id` (DATA only)                              |
| `sender`, `target_application`        | `ClprMessage` (DATA only)                                           |
| `message_data`                        | `ClprMessage.message_data` or `ClprMessageReply.message_reply_data` |
| `reply_to_message_id`, `reply_status` | `ClprMessageReply.message_id`/`status` (RESPONSE only)              |
| `control_message`                     | `ClprControlMessage` (CONTROL only)                                 |

### Distribution (`v2`)

`clpr_message` is distributed by `channel_id`. `clpr_channel`, `clpr_channel_history`, `clpr_connector(_history)` and
`clpr_message_lookup` are colocated with it by `channel_id`. `clpr_ledger_configuration`, `clpr_endpoint_manifest` and
`clpr_maintenance` are not distributed.

## Importer Module Changes

- **Domain** (`common/.../domain/clpr`): `AbstractClprChannel` with `ClprChannel`/`ClprChannelHistory`,
  `AbstractClprConnector` with `ClprConnector`/`ClprConnectorHistory`, `ClprLedgerConfiguration`,
  `ClprEndpointManifest`, `ClprMaintenance`, `ClprMessage`, `ClprMessageLookup`, and value types (`ClprThrottle`,
  `ClprEndpoint`, `ClprServiceEndpoint`, `ClprEndpointListHolder`, `ClprControlMessage`, `ClprConfigUpdate`,
  `ClprControlConfiguration`).
- **Handlers**: `ClprCreateChannelTransactionHandler`, `ClprDeleteChannelTransactionHandler`,
  `ClprCreateConnectorTransactionHandler`, `ClprDeleteConnectorTransactionHandler`,
  `ClprMaintenanceTransactionHandler`, `ClprStateChangeHandler`, with `ClprStateChangeUtil`, `ClprThrottleConverter`,
  `ClprLedgerConfigurationService` and `ClprEndpointManifestService`. A successful transaction missing an expected
  state change is a recoverable error.
- **`EntityListener`**: `onClprChannel`, `onClprConnector`, `onClprEndpointManifest`, `onClprLedgerConfiguration`,
  `onClprMaintenance`, `onClprMessage`, gated by `hiero.mirror.importer.parser.record.entity.persist.clpr`
  (default `true`).
- **Repositories**: `ClprChannelRepository`, `ClprChannelHistoryRepository`, `ClprConnectorRepository`,
  `ClprConnectorHistoryRepository`, `ClprLedgerConfigurationRepository`, `ClprEndpointManifestRepository`,
  `ClprMaintenanceRepository`, `ClprMessageRepository`, `ClprMessageLookupRepository`.

## REST API Implementation

Five read endpoints in `rest-java` (`ClprController`, `ClprServiceImpl`, jOOQ repositories, MapStruct mappers),
documented in `rest/api/v1/openapi.yml`. Byte fields are hex encoded; timestamps are `seconds.nanoseconds`. Unknown
enum values are returned as `UNKNOWN`.

### 1. Channels API

```
GET /api/v1/clpr/channels
```

| Parameter    | Description                                                                                                                            |
| ------------ | -------------------------------------------------------------------------------------------------------------------------------------- |
| `channel.id` | Returns one Channel                                                                                                                    |
| `status`     | `ACTIVE`, `PAUSED`, `CLOSING`, `DRAINED` or `CLOSED`; `UNKNOWN` is rejected                                                            |
| `timestamp`  | Filters/paginates by `created_timestamp`; with `channel.id`, `eq:` becomes `lte:` and returns the Channel's state as of this timestamp |
| `limit`      | 1–100, default 25                                                                                                                      |
| `order`      | `asc` or `desc` (default)                                                                                                              |

Response fields: `acked_message_id`, `chain_id`, `channel_context`, `channel_id`, `config_proof_bytes`,
`created_timestamp`, `endpoint_manifest` (`endpoints`, `version`), `endpoint_manifest_proof_bytes`,
`endpoint_manifest_proof_timestamp`, `endpoint_manifest_version`, `last_config_timestamp`, `next_message_id`,
`peer_config_timestamp`, `peer_manifest_recovered`, `peer_throttles`, `peer_verifier`, `received_message_id`,
`received_running_hash`, `salt`, `sent_running_hash`, `status`, `timestamp` (`from`/`to`), `trust_anchor`,
`trust_anchor_id`, `verifier_contract_id`, `verifier_fingerprint`.

### 2. Messages per Channel API

```
GET /api/v1/clpr/channels/{channelId}/messages
```

| Parameter      | Description                                                                                         |
| -------------- | --------------------------------------------------------------------------------------------------- |
| `connector.id` | `eq:` only; matches `DATA` messages                                                                 |
| `message.id`   | Sort/pagination key. `eq`, `gt`, `gte`, `lt`, `lte`; at most one lower and one upper bound; no `ne` |
| `limit`        | 1–100, default 25                                                                                   |
| `order`        | `asc` or `desc` (default)                                                                           |

The service reads `clpr_message_lookup` to select partitions. With `connector.id`, it uses the connector's message
counts, counting only partitions fully inside the `message.id` range.

Response fields: `channel_id`, `connector_id`, `message_data`, `message_id`, `reply_status`, `reply_to_message_id`,
`running_hash`, `sender`, `target_application`, `timestamp`, `type` (`DATA`, `RESPONSE`, `CONTROL`, `UNKNOWN`).

### 3. Connectors API

```
GET /api/v1/clpr/channels/{channelId}/connectors
```

| Parameter      | Description                                                                                                |
| -------------- | ---------------------------------------------------------------------------------------------------------- |
| `connector.id` | `eq:` only; with it, `timestamp` (`eq:` becomes `lte:`) returns the Connector's state as of that timestamp |
| `timestamp`    | Filters/paginates by `created_timestamp`; `eq`, `gt`, `gte`, `lt`, `lte`; no `ne`                          |
| `limit`        | 1–100, default 25                                                                                          |
| `order`        | `asc` or `desc` (default)                                                                                  |

Response fields: `admin_key`, `channel_id`, `connector_contract_id`, `connector_id`, `created_timestamp`, `deleted`,
`identity_key`, `in_flight_message_count`, `locked_stake`, `salt`, `slash_count`, `stake_recipient_id`, `timestamp`.

### 4. Ledger Configuration API

```
GET /api/v1/clpr/configuration
```

Returns the latest row, or with `timestamp`, the latest row whose `consensus_timestamp` is in range; `404` if none.
Fields: `chain_id`, `configuration_timestamp`, `consensus_timestamp`, `initial_trust_anchor`,
`initial_trust_anchor_id`, `protocol_version`, `service_address`, `throttles`.

### 5. Endpoint Manifest API

```
GET /api/v1/clpr/endpoint-manifest
```

Same selection as the configuration API. Fields: `consensus_timestamp`, `endpoints`, `service_address`, `version`.

## Testing Strategy

- **Unit/repository**: `Clpr*TransactionHandlerTest`, `ClprStateChangeHandlerTest`, `ClprStateChangeUtilTest`,
  `ClprThrottleConverterTest`, singleton service tests, `ClprTransformerTest`, `ClprMessageLookupEntityListenerTest`,
  repository tests per table.
- **Integration**: `EntityRecordItemListenerClprTest`, `ClprBlockFileE2ETest`, `PartitionMaintenanceV1Test`,
  `SqlEntityListenerTest`.
- **REST**: `rest-java` controller, service and repository tests per endpoint.
- **k6**: `tools/k6/src/rest-java/test/clpr{Channels,Messages,Connectors,Configuration,EndpointManifest}.js`.

## Non-Functional Requirements

- **Performance**: read APIs target p95 < 500ms.
- **Scalability**: message reads prune partitions through `clpr_message_lookup`. Messages per Channel and Connectors
  are shard-local; Channels only with `channel.id`.
- **Reliability**: a successful transaction missing an expected state change raises a recoverable error.
