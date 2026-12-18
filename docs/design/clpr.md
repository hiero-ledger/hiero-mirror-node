# HIP-1535 CLPR Mirror Node Support - Design Document

## Overview

This design document outlines the implementation plan for supporting [HIP-1535](https://github.com/hiero-ledger/hiero-improvement-proposals/blob/main/HIP/hip-1535.md)
CLPR ("Clipper") in the Hiero mirror node. CLPR is a native Hiero service that lets a Hiero network exchange
ordered, reliable messages with peer ledgers (Hiero or non-Hiero) without a bridge or intermediary validator set.
The implementation will enable ingestion, storage, and querying of CLPR on-ledger state — Channels, Connectors,
the message queue, and ledger/endpoint configuration.

## Goals

- Ingest all new CLPR transaction types and persist their resulting state to the database (Channels, Connectors,
  ledger configuration, endpoint manifest, and the message queue).
- Model Channel and Connector state with full history, consistent with how other long-lived, mutable Hiero
  entities (tokens, topics, schedules) are tracked in this codebase.
- Model the CLPR message queue (Data/Response/Control payloads) as an append-only ledger suitable for audit and
  reconciliation.
- Expose CLPR state through the mirror node's read APIs so application developers, Connector Operators, and
  auditors can inspect Channel/Connector health and message history without running their own node.
- Capture the response-code and signal fields (`ClprChannelStatus`, `ClprMessageReplyStatus`, slash counts) needed
  to reconstruct the protocol's economic and lifecycle behavior.

## Non-Goals

- Verifying CLPR state proofs, bundle payloads, or trust anchor rotations — this is Hiero consensus-node and
  verifier-contract responsibility. The mirror node only records what the consensus node already decided.
- Acting as a CLPR endpoint, relaying bundles, or participating in the sync protocol.
- Indexing the Hiero-internal, non-cross-ledger mechanisms that never reach consensus state in a portable form:
  `ClprEndpointManifestConstruction` bookkeeping beyond the finalized manifest, and `ClprPeerEndpoints` (explicitly
  node-local, non-consensus state per its proto doc comment).
- Decoding or interpreting `bundle_payload`, verifier proof bytes, or application `message_data`/`message_reply_data`
  — these are opaque per HIP-1535 ("Applications MUST treat all cross-ledger payloads ... as untrusted input");
  the mirror node stores them as opaque bytes only.
- Rosetta, gRPC, GraphQL, or web3 support for CLPR — scoped to REST (`rest-java`) only for this iteration.
- Message redaction (`ClprRedactMessage`). HIP-1535 states this mechanism was removed from the specification under
  Rejected Ideas; this design follows the HIP text and does not persist or expose it, despite the reference
  implementation's proto still defining it.

## Background

CLPR (Cross Ledger Protocol) lets a Hiero network exchange arbitrary payloads with a peer ledger, with every claim
about the peer's state authenticated by a pluggable **verifier contract** rather than a bridge validator set. Key
concepts from the HIP:

- **Channel** — a permissionless, 32-byte-ID entity representing a communication path to one peer CLPR Service
  instance, bound at creation to one immutable verifier contract. A Channel moves through a lifecycle of
  `ACTIVE ⇄ PAUSED → CLOSING → DRAINED → CLOSED`. It is created in `ACTIVE` by a single `ClprCreateChannel`
  transaction.
- **Connector** — an economic actor, created by a single `ClprCreateConnector` transaction, that authorizes messages
  on one ledger and pays for their execution on the other via a locked, slashable stake plus a funded balance.
- **Message / Bundle** — messages (Data, Response, or Control) travel in an ordered, per-Channel queue sharing one
  running-hash chain, and are relayed between ledgers in **bundles** submitted as `ClprSubmitBundle` transactions.
  Every Data Message produces exactly one Response Message.
- **Endpoint / Endpoint Manifest** — on Hiero, every consensus node is automatically an endpoint; the manifest is
  derived from the roster via an internal, per-node self-publication transaction (`ClprEndpointPublication`) and a
  manifest-construction process, and is exposed as a queryable singleton.
- **Ledger Configuration** — a singleton per CLPR Service holding `ChainID`, protocol version, and throttle limits,
  admin-updatable via `ClprUpdateLedgerConfiguration`.

## Architecture

CLPR transactions flow through the mirror node's existing, single transaction-processing pipeline — there is no
separate ingestion path for CLPR:

1. The CLPR `TransactionBody` cases `clprCreateChannel`, `clprDeleteChannel`, `clprCreateConnector`,
   `clprDeleteConnector` and `clprMaintenance` get a dedicated `TransactionHandler`, the same as any other transaction
   type (see [Importer Module Changes](#importer-module-changes)). `clprSubmitBundle` and
   `clprUpdateLedgerConfiguration` have no dedicated handler; their state changes are persisted by
   `ClprStateChangeHandler` (see point 5).
2. **Most CLPR fields (e.g. `ClprSubmitBundle`'s dispatched messages, a Channel's `trust_anchor`) only exist as
   `state_changes.proto` `StateChange` entries**, so a `TransactionHandler` can't read them off the transaction body or
   `TransactionRecord`. The fix: add a `ClprContext`
   (`common/src/main/java/org/hiero/mirror/common/domain/transaction/ClprContext.java`) to `RecordItem`, populated by
   block stream transformers that read `StateChangeContext` at build time. Since CLPR has no legacy record-stream
   carrier, this design assumes block-stream-only delivery. The fields:

   | Field                                                         | Type                                                      | Populated by                                                                                                                     |
   | ------------------------------------------------------------- | --------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------- |
   | `clprChannels`                                                | `List<ClprChannelEntry>` (key, value, map update)         | `AbstractBlockTransactionTransformer`; `ClprCreateChannelTransformer`/`ClprDeleteChannelTransformer` for the single-channel case |
   | `clprConnectors`                                              | `List<ClprConnectorEntry>`                                | `AbstractBlockTransactionTransformer`; `ClprCreateConnectorTransformer`                                                          |
   | `clprConnectorsRemoved`                                       | `List<ClprConnectorKey>` (banned by slashing)             | `AbstractBlockTransactionTransformer`                                                                                            |
   | `clprMessages`                                                | `List<StateChangeContext.ClprMessageEntry>` (key + value) | `AbstractBlockTransactionTransformer`                                                                                            |
   | `clprEndpointManifestUpdate`, `clprLedgerConfigurationUpdate` | `SingletonUpdateChange` (full or partial)                 | `ClprMaintenanceTransformer`, `ClprUpdateLedgerConfigurationTransformer`                                                         |

   `AbstractBlockTransactionTransformer` populates the channel, connector and message fields for every successful,
   non-nested transaction that has CLPR state changes.

   **Rule: wherever a field exists on both a state change and the transaction body, this design reads it from the
   state change** — the transaction body is used only for fields genuinely absent from state.

3. The importer persists to PostgreSQL following the existing current + history table pattern.
4. `rest-java` (jOOQ-based) exposes read endpoints over the persisted state.
5. **CLPR state changes are not confined to the transaction types above.** They are persisted generically by
   `ClprStateChangeHandler.process()`, which `EntityRecordItemListener` calls for every successful transaction when
   `persist.clpr` is enabled. It is a no-op when the `RecordItem` has no `ClprContext`, and skips the types whose own
   handler writes the channel/connector (`CLPRCREATECHANNEL`, `CLPRDELETECHANNEL`, `CLPRCREATECONNECTOR`,
   `CLPRDELETECONNECTOR`). It covers:

   - **`ClprSubmitBundle`** — message rows, Channel and Connector patches, and banned Connectors.
   - **`sendMessage`** — a system-contract call (`ClprSystemContract`) made inside a `ContractCall` or
     `EthereumTransaction`. `SendMessageCall.execute()` calls `ClprServiceApi.sendMessage(...)` synchronously inside
     that same transaction, so its state changes (outbound Data message, Channel `next_message_id`/`sent_running_hash`,
     Connector `in_flight_message_count`) land in that transaction's own `StateChanges`. CLPR state changes carry
     dedicated `StateIdentifier`s (`STATE_ID_CLPR_MESSAGE_QUEUE`/`STATE_ID_CLPR_CHANNELS`/`STATE_ID_CLPR_CONNECTORS`), so
     no detection of which contract was called is needed. No new tables: the writes land in
     `clpr_message`/`clpr_channel`/`clpr_connector`.
   - **The ledger configuration and endpoint manifest singletons** — written by `ClprUpdateLedgerConfiguration` and by
     `ClprMaintenance` (`TransactionBody` field 92), a system-initiated, block-stream-only transaction tagged with a
     `ClprMaintenanceReason` (`GENESIS_INITIALIZATION`, `UPGRADE_INITIALIZATION`, `UPGRADE_ROSTER_RECONCILIATION`,
     `ENDPOINT_MANIFEST_RECONCILIATION`). A single firing can touch either singleton or both, so each is checked
     independently. `ClprMaintenanceTransactionHandler` only records the `reason` in `clpr_maintenance`.

   A state change can be partial (`partial = true`, listing the changed or cleared fields). Channel and Connector
   patches write only the present fields. A partial singleton update is merged against the last known full value, held
   in a one-entry Caffeine cache (`ClprLedgerConfigurationService`/`ClprEndpointManifestService`,
   `hiero.mirror.importer.cache.clprLedgerConfiguration`/`clprEndpointManifest`); a missing baseline is a recoverable
   error.

This covers the transaction-anchored cases in the inventory below, plus `sendMessage` (point 5 above).

`ClprEndpointPublicationTransactionBody` (field 91) and the `ClprEndpointManifestConstruction` singleton are a
separate, Hiero-internal concern (explicitly called out as "not part of the cross-ledger CLPR spec" in the proto
docs) — the mirror node only needs the _finalized_ `ClprEndpointManifest`, not the in-flight construction
bookkeeping (see [Non-Goals](#non-goals)).

## Transaction & Query Inventory

All CLPR transaction types in scope for this design, keyed by `TransactionBody` field number (see `TransactionType`).
`ClprRedactMessage` is deliberately excluded — see [Non-Goals](#non-goals). `ClprEndpointPublication` (91) and
`ClprEvictPeerEndpoint` (93) are Hiero-internal and have a `TransactionType` but no handler or table.

| Field | `TransactionType`               | What mirror node must persist                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |
| ----- | ------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 82    | `CLPRUPDATELEDGERCONFIGURATION` | Insert a new `clpr_ledger_configuration` row keyed by this transaction's `consensus_timestamp`, populated from the `clpr_ledger_configuration_value` state change by `ClprStateChangeHandler` — `protocol_version`/`chain_id` are immutable past genesis and always reflect existing state regardless of what's submitted, and `initial_trust_anchor`/`initial_trust_anchor_id` are never on the transaction body.                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| 94    | `CLPRCREATECHANNEL`             | Insert the new `clpr_channel` row from the `clpr_channel_value` state change (via `ClprCreateChannelTransformer`) plus `config_proof_bytes`/`endpoint_manifest_proof_bytes`/`peer_verifier`/`salt` directly off this transaction's body, since none exist on `ClprChannel` state. The entity is the `verifier_contract`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| 85    | `CLPRDELETECHANNEL`             | Patch the `clpr_channel` row from the resulting `clpr_channel_value` state change (via `ClprDeleteChannelTransformer`): status moves toward `CLOSING`/`DRAINED`/`CLOSED`. Always historizes.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                               |
| 86    | `CLPRSUBMITBUNDLE`              | `ClprStateChangeHandler` appends `clpr_message` rows for the dispatched `ClprMessage`/`ClprControlMessage` entries and `ClprMessageReply` entries this ledger itself generated answering inbound Data (from the `clpr_message_key`/`clpr_message_value` state changes); updates the Channel's `next_message_id`/`received_message_id`/`acked_message_id`/running hashes/status from `clpr_channel_value`, and the sending and receiving Connectors' `in_flight_message_count`/`slash_count` from `clpr_connector_value`. A Connector whose `slash_count` crosses the ban threshold is removed from state; a `clpr_connector_value` deletion sets `deleted = true`. A reply confirming this ledger's own earlier outbound Data arrives as a `clpr_message_value` deletion, not a new row. `connector_id` is read for Data rows and is `null` for Response and Control rows. |
| 88    | `CLPRCREATECONNECTOR`           | Insert a `clpr_connector` row keyed by `(channel_id, connector_id)`, with every field read from this transaction's body (`admin_key`, `channel_id`, `connector_id`, `identity_key`, `locked_stake`, `salt`). The entity is the `connector_contract`.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                       |
| 89    | `CLPRDELETECONNECTOR`           | Set `deleted = true` on the `clpr_connector` row by `(channel_id, connector_id)` and record `stake_recipient_id` from this transaction's body. `stake_recipient_id IS NOT NULL` distinguishes a voluntary deletion from a ban.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| 92    | `CLPRMAINTENANCE`               | System-initiated. Insert a `clpr_maintenance` row with the `reason`, and insert a `clpr_ledger_configuration` and/or `clpr_endpoint_manifest` row, via `ClprStateChangeHandler`, for each singleton state change present on this firing. This is the only source for each singleton table's very first row.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |

## Database Schema Design

**Channel** and **Connector** get current + history table pairs (their state mutates repeatedly over their
lifetime and history has audit value per HIP-1535). **Ledger configuration**, the **endpoint manifest** and **maintenance** are
each a single, append-only table keyed by `consensus_timestamp`: every update is a complete, self-sufficient
value, so the latest row is simply the one with the highest `consensus_timestamp`, with no separate history pair
needed. The **message queue** is likewise append-only (each `(channel_id, message_id)` is written once and never
mutated), so it too is modeled as a single table, not a current/history pair.

Table and column definitions are identical between the `v1` and `v2` (Citus) migrations.

`status`, message type, reply status and maintenance reason are stored as `smallint` proto wire numbers (e.g.
`clpr_channel.status`: 0=PENDING, 1=ACTIVE, 2=PAUSED, 3=CLOSING, 4=DRAINED, 5=CLOSED), not native enums, so a value
from a newer consensus node isn't lost. The REST layer maps an unrecognized value to `UNKNOWN`.

A Channel and a Connector are each created by a single transaction, so `clpr_channel` is keyed by `channel_id` and
`clpr_connector` by `(channel_id, connector_id)`, with no pending state.

### 1. Channel Tables

```sql
-- V1.132.0 / V1.133.2 (v1), V2.37.0 / V2.38.2 (v2)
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

create index if not exists clpr_channel__created_timestamp
    on clpr_channel (created_timestamp);

create index if not exists clpr_channel__status
    on clpr_channel (status, created_timestamp);

create table if not exists clpr_channel_history
(
    like clpr_channel including defaults
);

create index if not exists clpr_channel_history__channel_id_timestamp_range
    on clpr_channel_history using gist (channel_id, timestamp_range);

-- v2 only
call create_distributed_table_if_not_exists('clpr_channel', 'channel_id', 'clpr_message');
call create_distributed_table_if_not_exists('clpr_channel_history', 'channel_id', 'clpr_channel');
```

The history index leads with `channel_id` since the as-of queries filter by the distribution column and the id, then
overlap the timestamp range.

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

create table if not exists clpr_connector_history
(
    like clpr_connector including defaults
);

create index if not exists clpr_connector_history__channel_connector_timestamp_range
    on clpr_connector_history using gist (channel_id, connector_id, timestamp_range);

-- v2 only
call create_distributed_table_if_not_exists('clpr_connector', 'channel_id', 'clpr_channel');
call create_distributed_table_if_not_exists('clpr_connector_history', 'channel_id', 'clpr_connector');
```

`channelId` is a required path param on [Connectors](#3-connectors-api), same as
[Messages per Channel](#2-messages-per-channel-api), so every query is shard-local in `v2`.

### 3. Ledger Configuration, Endpoint Manifest and Maintenance

```sql
create table if not exists clpr_ledger_configuration
(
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

create table if not exists clpr_endpoint_manifest
(
    consensus_timestamp   bigint      not null,
    version               bigint      not null,
    endpoints             jsonb       not null,
    service_address       bytea       not null,

    primary key (consensus_timestamp)
);

create table if not exists clpr_maintenance
(
    consensus_timestamp   bigint      not null,
    reason                smallint    not null,

    primary key (consensus_timestamp)
);
```

`configuration_timestamp` is the timestamp embedded in the consensus node configuration, which at genesis and after
schema migrations can differ from the consensus timestamp of the transaction externalizing the state.

### 4. Message Queue (Append-Only)

`clpr_channel`, `clpr_connector`, and `clpr_message` all stay colocated by `channel_id`. This keeps `Messages
per Channel` and `Connectors` (both require `channelId` in the path) shard-local: Citus can route both straight to
the one shard that `channel_id` hashes to, without touching any other shard.

Colocation only solves _which shard_ a query hits, though — it says nothing about _which time partition within that
shard_. `clpr_message` is time-partitioned by `consensus_timestamp` (for the reasons in
[Performance Considerations](#2-performance-considerations)), but messages are read by `(channel_id, message_id)`, and
a message id carries no partition key. So `clpr_message` needs both: colocation (shard pruning) _and_ a way to map a
message id to a partition (partition pruning) — they're independent mechanisms solving two different dimensions, not
alternatives to each other. The `clpr_message_lookup` table supplies the latter: per channel, connector and
`clpr_message` partition, it holds the first and last message id, the message count and the consensus timestamp span
stored there, so readers select only the partitions that can hold the requested messages, the same way
`topic_message_lookup` does for topic messages. The row of a whole channel has an empty `connector_id`, and a Data
message also updates the row of its connector. A connector's message ids are sparse within its channel's, so the
message count is what lets a reader know how many partitions it needs to fill a page. The count is only a hint, since
retention can remove messages without updating it, so a reader that comes up short continues with the next partition
instead of trusting it. The updated columns (last message id, count, timestamp span) aren't indexed and the first
message id never changes, so the frequent upserts can be heap only tuple (HOT) updates, and the table's fill factor
leaves room for them. The importer maintains it in `ClprMessageLookupEntityListener`, controlled by `persist.clpr`.

**`clpr_message` is time-partitioned by `consensus_timestamp` in both `v1` and `v2`.** Message volume grows with
total network lifetime, not with sharding, so a `v1` (non-Citus) deployment accumulates the same unbounded growth
as `v2` — leaving `v1` unpartitioned would just mean no partition pruning is possible there at all. The table and
index structure ends up identical between profiles; the only real differences are how partitions get created (`v2`
has a Citus helper; `v1` does not) and `v2`'s additional `create_distributed_table` calls.

Postgres requires a unique key on a partitioned table to include the partition column, so `(channel_id, message_id)`
cannot be a primary key without `consensus_timestamp`. Record files are never replayed, so the importer already
guarantees message ids are unique per channel and the database doesn't need to enforce it. `clpr_message` therefore
has no primary key in either profile and uses plain indexes instead, which also avoids the cost of maintaining a
constraint. Reads are not ordered or filtered by timestamp, so there are no timestamp indexes.

#### `v1`

```sql
-- V1.132.0 / V1.133.2 / V1.134.0
create table if not exists clpr_message
(
    consensus_timestamp    bigint                      not null,
    message_id             bigint                      not null,
    reply_to_message_id    bigint,
    channel_id             bytea                       not null,
    connector_id           bytea,
    control_message        jsonb,
    message_data           bytea,
    running_hash           bytea                       not null,
    sender                 bytea,
    target_application     bytea,
    message_type           smallint                    not null,
    reply_status           smallint
) partition by range (consensus_timestamp);

create index if not exists clpr_message__channel_id_message_id
    on clpr_message (channel_id, message_id);

-- Partial index: only DATA messages ever have a non-null connector_id, so Response and Control rows (the other
-- two thirds of the table) never enter this index at all.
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

`V1.132.0` creates the initial partitions with a temporary `partition_clpr_message()` procedure (also setting each
partition's autovacuum insert thresholds), then drops it. For ongoing partitions, `create_mirror_node_time_partitions()`
in `R__time_partition_maintenance.sql` calls `create_time_partition_for_table('clpr_message', 6000000)`.

#### `v2`

```sql
-- V2.37.0 / V2.38.2 / V2.39.0
create table if not exists clpr_message
(
    consensus_timestamp    bigint                      not null,
    message_id             bigint                      not null,
    reply_to_message_id    bigint,
    channel_id             bytea                       not null,
    connector_id           bytea,
    control_message        jsonb,
    message_data           bytea,
    running_hash           bytea                       not null,
    sender                 bytea,
    target_application     bytea,
    message_type           smallint                    not null,
    reply_status           smallint
) partition by range (consensus_timestamp);

create index if not exists clpr_message__channel_id_message_id
    on clpr_message (channel_id, message_id);

-- Partial index: only DATA messages ever have a non-null connector_id, so Response and Control rows (the other
-- two thirds of the table) never enter this index at all.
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

select create_distributed_table('clpr_message', 'channel_id', colocate_with => 'clpr_channel');
select create_distributed_table('clpr_message_lookup', 'channel_id', colocate_with => 'clpr_message');

select create_time_partitions(table_name := 'public.clpr_message',
                              partition_interval := ${partitionTimeInterval},
                              start_from := ${partitionStartDate}::timestamptz,
                              end_at := CURRENT_TIMESTAMP + ${partitionTimeInterval});
```

**`message_data` is shared between Data and Response rows.** It holds `ClprMessage.message_data` for Data rows and
`ClprMessageReply.message_reply_data` for Response rows, keyed off `message_type`, and is `null` for Control rows.
Control rows instead populate `control_message`, the complete `ClprControlMessage` including its `payload` oneof (so
future variants need no schema change), stored as `jsonb`; it is `null` for Data and Response rows.

**Response rows are only ones this ledger generated, answering inbound Data.** When the sending ledger gets a reply
for its own outbound Data, state only shows a `clpr_message_value` deletion carrying the key, with no status or
content, so nothing is inserted. The earlier Data row stays as-is, and the reply is visible only through
`clpr_channel.acked_message_id`/`received_message_id` advancing. The importer must not look up
its earlier Data row by `(channel_id, message_id)` alone: the table is time-partitioned and the reply carries no
timestamp, so that lookup would scan every partition.

**`connector_id` is not available for every message type.** Data rows carry it directly and Control rows have none.
`ClprMessageReply` has no `connector_id` on the wire, and the inbound Data it answers is never persisted to state, so
it is `null` for Response rows, like Control rows.

The `(channel_id, connector_id, message_id)` index serves the `connector.id`-filtered lookup in
[Messages per Channel](#2-messages-per-channel-api), using the same `message_id` key as every other read there.
`Messages per Channel` and `Connectors` are always shard-local because both require `channelId` in the path;
`Channels` is shard-local only when filtered by `channel.id` (see [Channels API](#1-channels-api)). Shard-local
doesn't mean partition-local: `clpr_message_lookup` is what prunes a Messages per Channel query to the right
partitions.

> **Distribution strategy.** `channel_id` and `connector_id` are protocol-level 32-byte values with no numeric
> entity id. Since `channel_id` is the root of the natural parent-child relationship (Connectors and Messages both
> belong to exactly one Channel), `clpr_message` is hash-distributed by `channel_id`, and
> `clpr_channel`/`clpr_channel_history`, `clpr_connector(_history)` and `clpr_message_lookup` are colocated with it by
> `channel_id`, so per-channel queries stay shard-local in `v2`. `clpr_message` is additionally time-partitioned by
> `consensus_timestamp` in both profiles (see above) — distribution (shard dimension, `v2` only) and partitioning
> (time dimension, both profiles) are orthogonal and both apply to it. `clpr_ledger_configuration`,
> `clpr_endpoint_manifest` and `clpr_maintenance` stay plain, undistributed tables: none is joined against from a
> distributed table, and each has a write pattern too low-volume to need sharding.
>
> **Open risk, not yet resolved**: each Channel represents a whole cross-ledger relationship, so there will
> realistically be too few of them to spread evenly across 16 shards — a busy Channel's entire
> `clpr_connector`/`clpr_message` volume concentrates on whichever one shard its `channel_id` hashes to. This
> design accepts that concentration for now, rather than distributing by a uniform hash column with no colocation,
> which would eliminate the hotspot at the cost of making every query scatter-gather.

## Importer Module Changes

### 1. Domain Models

#### AbstractClprChannel.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/AbstractClprChannel.java
@Upsertable(history = true, skipPartialUpdate = true)
public abstract class AbstractClprChannel implements History {

    @Id
    private byte[] channelId;

    // ...
}
```

#### ClprChannel.java / ClprChannelHistory.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprChannel.java
public class ClprChannel extends AbstractClprChannel {
    // Only the parent class should contain fields so that they're shared with both the history and non-history tables.
}
```

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprChannelHistory.java
public class ClprChannelHistory extends AbstractClprChannel {
    // Only the parent class should contain fields so that they're shared with both the history and non-history tables.
}
```

`skipPartialUpdate = true` drops an update that never saw its create — the same safeguard `AbstractToken` uses.

**Field sources:**

Fields sourced from the `clpr_channel_value` state change are read from the complete or partial `ClprChannel` value.

`ClprStateChangeHandler` sets `timestampRange` on a `clpr_channel` update only when it historizes: a full state change
always does, and a partial one does only when it touches a field other than the counters (`next_message_id`,
`acked_message_id`, `sent_running_hash`, `received_message_id`, `received_running_hash`). A counter-only update leaves it
unset, the same mechanism `Entity.balance` uses to avoid a history row per transfer (`upsert_history.vm`'s "non-history
rows" branch treats a null `timestampRange` as a patch to the current row only; `SqlEntityListener.mergeClprChannel`
has the matching in-memory merge branch for same-block-file batches). `ClprCreateChannel` and `ClprDeleteChannel`
always set `timestampRange`.

| Field                               | Access path                                                                              | Set by                                                       |
| ----------------------------------- | ---------------------------------------------------------------------------------------- | ------------------------------------------------------------ |
| `channel_id`                        | `clpr_channel_value` state change (`ClprChannel.channel_id`)                             | `ClprCreateChannel`                                          |
| `created_timestamp`                 | Derived (consensus timestamp)                                                            | `ClprCreateChannel`                                          |
| `verifier_contract_id`              | `ClprCreateChannel.verifier_contract` (the transaction's entity)                         | `ClprCreateChannel`                                          |
| `chain_id`                          | `clpr_channel_value` state change (immutable past creation)                              | `ClprCreateChannel`                                          |
| `verifier_fingerprint`              | `clpr_channel_value` state change (immutable past creation)                              | `ClprCreateChannel`                                          |
| `channel_context`                   | `clpr_channel_value` state change (immutable past creation)                              | `ClprCreateChannel`                                          |
| `status`                            | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `next_message_id` (counter)         | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `acked_message_id` (counter)        | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `sent_running_hash` (counter)       | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `received_message_id` (counter)     | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `received_running_hash` (counter)   | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `trust_anchor`                      | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `trust_anchor_id`                   | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `endpoint_manifest`                 | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `endpoint_manifest_version`         | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `endpoint_manifest_proof_timestamp` | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `last_config_timestamp`             | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `peer_config_timestamp`             | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `peer_manifest_recovered`           | `clpr_channel_value` state change                                                        | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `peer_max_*` (7 throttle columns)   | `clpr_channel_value` state change (`peer_throttles`)                                     | `ClprCreateChannel`, `ClprSubmitBundle`, `ClprDeleteChannel` |
| `config_proof_bytes`                | `TransactionBody` (`ClprCreateChannel.config_proof_bytes`); not on real state            | `ClprCreateChannel`                                          |
| `endpoint_manifest_proof_bytes`     | `TransactionBody` (`ClprCreateChannel.endpoint_manifest_proof_bytes`); not on real state | `ClprCreateChannel`                                          |
| `peer_verifier`                     | `TransactionBody` (`ClprCreateChannel.peer_verifier`); not on real state                 | `ClprCreateChannel`                                          |
| `salt`                              | `TransactionBody` (`ClprCreateChannel.salt`); not on real state                          | `ClprCreateChannel`                                          |
| `timestamp_range`                   | Framework-managed (`@Upsertable`)                                                        | —                                                            |

#### AbstractClprConnector.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/AbstractClprConnector.java
@Upsertable(history = true, skipPartialUpdate = true)
public abstract class AbstractClprConnector implements History {

    private byte[] channelId;
    private byte[] connectorId;

    // ...
}
```

#### ClprConnector.java / ClprConnectorHistory.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprConnector.java
public class ClprConnector extends AbstractClprConnector {
    // Only the parent class should contain fields so that they're shared with both the history and non-history tables.
}
```

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprConnectorHistory.java
public class ClprConnectorHistory extends AbstractClprConnector {
    // Only the parent class should contain fields so that they're shared with both the history and non-history tables.
}
```

`skipPartialUpdate = true` drops an update that never saw its create — the same safeguard `AbstractToken` uses.
`ClprStateChangeHandler` sets `timestampRange` on a `clpr_connector` update only when it historizes: a full state change
always does, and a partial one does only when it touches `connector_contract`, `admin_key`, `locked_stake` or
`slash_count`. An `in_flight_message_count`-only update doesn't. A ban (`clpr_connector_value` deletion) always sets
`deleted = true` and `timestampRange`.

**Field sources:**

| Field                               | Access path                                                                                                                                                                                                                                                                                                           | Set by                                                                    |
| ----------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------- |
| `channel_id`                        | `TransactionBody` (`ClprCreateConnector.channel_id`, `ClprDeleteConnector.channel_id`)                                                                                                                                                                                                                                | `ClprCreateConnector`, `ClprDeleteConnector`                              |
| `connector_id`                      | `TransactionBody` (`ClprCreateConnector.connector_id`, `ClprDeleteConnector.connector_id`)                                                                                                                                                                                                                            | `ClprCreateConnector`, `ClprDeleteConnector`                              |
| `connector_contract_id`             | `TransactionBody` (`ClprCreateConnector.connector_contract`, the transaction's entity)                                                                                                                                                                                                                                | `ClprCreateConnector`                                                     |
| `admin_key`                         | `TransactionBody` (`ClprCreateConnector.admin_key`)                                                                                                                                                                                                                                                                   | `ClprCreateConnector`                                                     |
| `identity_key`                      | `TransactionBody` (`ClprCreateConnector.identity_key`); `connector_id` is `keccak256(identity_key, salt)`                                                                                                                                                                                                             | `ClprCreateConnector`                                                     |
| `salt`                              | `TransactionBody` (`ClprCreateConnector.salt`)                                                                                                                                                                                                                                                                        | `ClprCreateConnector`                                                     |
| `locked_stake` (counter)            | `TransactionBody` (`ClprCreateConnector.locked_stake`) at creation; thereafter the `clpr_connector_value` state change                                                                                                                                                                                                | `ClprCreateConnector` (initial); `ClprSubmitBundle` (ongoing)             |
| `in_flight_message_count` (counter) | `clpr_connector_value` state change                                                                                                                                                                                                                                                                                   | `ClprSubmitBundle`, `sendMessage`                                         |
| `slash_count` (counter)             | `clpr_connector_value` state change                                                                                                                                                                                                                                                                                   | `ClprSubmitBundle`                                                        |
| `created_timestamp`                 | Derived (consensus timestamp)                                                                                                                                                                                                                                                                                         | `ClprCreateConnector`                                                     |
| `deleted`                           | `false` on create; `true` on `ClprDeleteConnector`, and also on a ban (the Connector is removed from state once `slash_count` crosses the ban threshold; see [Transaction & Query Inventory](#transaction--query-inventory) field 86). `stake_recipient_id IS NOT NULL` distinguishes a voluntary deletion from a ban | `ClprCreateConnector`; `ClprDeleteConnector`; `ClprSubmitBundle` (on ban) |
| `stake_recipient_id`                | `TransactionBody` (`ClprDeleteConnector.stake_recipient`); no state equivalent                                                                                                                                                                                                                                        | `ClprDeleteConnector`                                                     |
| `timestamp_range`                   | Framework-managed (`@Upsertable`)                                                                                                                                                                                                                                                                                     | —                                                                         |

#### ClprLedgerConfiguration.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprLedgerConfiguration.java
public class ClprLedgerConfiguration implements Persistable<Long> {

    @jakarta.persistence.Id
    private long consensusTimestamp;

    // ...

    @Override
    public Long getId() {
        return consensusTimestamp;
    }

    @Override
    public boolean isNew() {
        return true; // every write is a fresh insert, never an update
    }
}
```

Every field's first row comes from `ClprMaintenance` (`GENESIS_INITIALIZATION` or `UPGRADE_INITIALIZATION`), since
`ClprUpdateLedgerConfiguration` is an admin action that presumes a configuration already exists.

**Field sources:**

| Field                       | Access path                                                                                                                                                 | Set by                                                         |
| --------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------- |
| `consensus_timestamp`       | Derived (consensus timestamp)                                                                                                                               | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `configuration_timestamp`   | `clpr_ledger_configuration_value` state change (`timestamp`, in nanos)                                                                                      | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `protocol_version`          | `clpr_ledger_configuration_value` state change, via `ClprUpdateLedgerConfigurationTransformer` — always the existing/genesis value, never the submitted one | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `chain_id`                  | `clpr_ledger_configuration_value` state change, via `ClprUpdateLedgerConfigurationTransformer` — always the existing/genesis value, never the submitted one | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `service_address`           | `clpr_ledger_configuration_value` state change (handler-resolved: the submitted value, or the CLPR system contract address if omitted)                      | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `initial_trust_anchor`      | `clpr_ledger_configuration_value` state change; never on the transaction body at all                                                                        | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `initial_trust_anchor_id`   | `clpr_ledger_configuration_value` state change; never on the transaction body at all                                                                        | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `max_gas_per_message`       | `clpr_ledger_configuration_value` state change (`throttles.max_gas_per_message`)                                                                            | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `max_local_endpoints`       | `clpr_ledger_configuration_value` state change (`throttles.max_local_endpoints`)                                                                            | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `max_message_payload_bytes` | `clpr_ledger_configuration_value` state change (`throttles.max_message_payload_bytes`)                                                                      | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `max_messages_per_bundle`   | `clpr_ledger_configuration_value` state change (`throttles.max_messages_per_bundle`)                                                                        | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `max_peer_endpoints`        | `clpr_ledger_configuration_value` state change (`throttles.max_peer_endpoints`)                                                                             | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `max_queue_depth`           | `clpr_ledger_configuration_value` state change (`throttles.max_queue_depth`)                                                                                | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |
| `max_sync_bytes`            | `clpr_ledger_configuration_value` state change (`throttles.max_sync_bytes`)                                                                                 | `ClprMaintenance` (first row); `ClprUpdateLedgerConfiguration` |

#### ClprEndpointManifest.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprEndpointManifest.java
public class ClprEndpointManifest implements Persistable<Long> {

    @jakarta.persistence.Id
    private long consensusTimestamp;

    // ...

    @Override
    public Long getId() {
        return consensusTimestamp;
    }

    @Override
    public boolean isNew() {
        return true; // every write is a fresh insert, never an update
    }
}
```

**Field sources:** sourced from the `clpr_endpoint_manifest_value` state change, via `ClprMaintenanceTransformer` and
`ClprStateChangeHandler` (see [Architecture](#architecture) point 5) — only when that firing of `ClprMaintenance`
actually changed this singleton; a firing that only touched the ledger configuration produces no
`clpr_endpoint_manifest` row.

| Field                 | Access path                                 | Set by            |
| --------------------- | ------------------------------------------- | ----------------- |
| `consensus_timestamp` | Derived (consensus timestamp)               | `ClprMaintenance` |
| `version`             | `clpr_endpoint_manifest_value` state change | `ClprMaintenance` |
| `service_address`     | `clpr_endpoint_manifest_value` state change | `ClprMaintenance` |
| `endpoints` (jsonb)   | `clpr_endpoint_manifest_value` state change | `ClprMaintenance` |

#### ClprMaintenance.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprMaintenance.java
public class ClprMaintenance implements Persistable<Long> {

    @jakarta.persistence.Id
    private long consensusTimestamp;

    private int reason; // raw ClprMaintenanceReason wire number

    @Override
    public Long getId() {
        return consensusTimestamp;
    }

    @Override
    public boolean isNew() {
        return true; // every write is a fresh insert, never an update
    }
}
```

`consensus_timestamp` is the transaction's consensus timestamp and `reason` comes from the `ClprMaintenance`
transaction body.

#### ClprMessage.java

```java
// common/src/main/java/org/hiero/mirror/common/domain/clpr/ClprMessage.java
@IdClass(ClprMessage.Id.class)
public class ClprMessage implements Persistable<ClprMessage.Id> {

    @jakarta.persistence.Id
    private byte[] channelId;

    @jakarta.persistence.Id
    private long messageId;

    // ...

    @Override
    public Id getId() {
        return new Id(channelId, messageId);
    }

    @Override
    public boolean isNew() {
        return true; // every write is a fresh insert, never an update
    }

    public static class Id implements Serializable {
        private byte[] channelId;
        private long messageId;
    }
}
```

**Field sources:** all sourced from the dispatched `clpr_message_key`/`clpr_message_value` state change, via
`ClprStateChangeHandler`, for rows this ledger generates — never for a reply confirming this ledger's own
outbound Data, which produces no row at all (see [Database Schema Design](#database-schema-design)).

| Field                     | Access path                                                                                                                       | Notes                                                                                                           |
| ------------------------- | --------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------- |
| `channel_id`              | `ClprMessageKey.channel_id`                                                                                                       |                                                                                                                 |
| `message_id`              | `ClprMessageKey.message_id`                                                                                                       |                                                                                                                 |
| `consensus_timestamp`     | Derived (consensus timestamp)                                                                                                     |                                                                                                                 |
| `running_hash`            | `ClprMessageValue.running_hash_after_processing`                                                                                  |                                                                                                                 |
| `message_type`            | `ClprMessageValue.payload` oneof field number (`message`=1, `message_reply`=2, `control`=3), stored raw; not itself a proto field |                                                                                                                 |
| `connector_id`            | `ClprMessage.connector_id`                                                                                                        | DATA rows only (also pending on generated RESPONSE rows, see [Database Schema Design](#database-schema-design)) |
| `sender`                  | `ClprMessage.sender`                                                                                                              | DATA rows only                                                                                                  |
| `target_application`      | `ClprMessage.target_application`                                                                                                  | DATA rows only                                                                                                  |
| `message_data`            | `ClprMessage.message_data` or `ClprMessageReply.message_reply_data`                                                               | DATA and generated-RESPONSE rows                                                                                |
| `reply_to_message_id`     | `ClprMessageReply.message_id`                                                                                                     | generated-RESPONSE rows only                                                                                    |
| `reply_status`            | `ClprMessageReply.status`                                                                                                         | generated-RESPONSE rows only                                                                                    |
| `control_message` (jsonb) | `ClprControlMessage` (complete, including its `payload` oneof)                                                                    | CONTROL rows only                                                                                               |

### 2. Transaction Handlers

One handler per `TransactionType` that has its own record-level data, following the existing
`@Named class extends AbstractTransactionHandler` pattern:

- `ClprCreateChannelTransactionHandler`
- `ClprDeleteChannelTransactionHandler`
- `ClprCreateConnectorTransactionHandler`
- `ClprDeleteConnectorTransactionHandler`
- `ClprMaintenanceTransactionHandler` — system-initiated; records only the `reason` in `clpr_maintenance`.

`ClprSubmitBundle` and `ClprUpdateLedgerConfiguration` have no dedicated handler: `ClprStateChangeHandler` persists
their state changes (see [Architecture](#architecture) point 5), along with those of `ClprMaintenance` and `sendMessage`.

Each new `TransactionType` constant is in `common/src/main/java/org/hiero/mirror/common/domain/transaction/TransactionType.java`,
keyed by each case's `TransactionBody` field number (e.g. `CLPRMAINTENANCE(92)`), not its `HederaFunctionality`
value.

`ClprCreateChannelTransactionHandler` and `ClprDeleteChannelTransactionHandler` read the Channel from the
`ClprContext` populated by their transformers; `ClprCreateChannelTransactionHandler` also reads
`config_proof_bytes`/`endpoint_manifest_proof_bytes`/`peer_verifier`/`salt` off the transaction body.
`ClprCreateConnectorTransactionHandler` and `ClprDeleteConnectorTransactionHandler` read only their own
`TransactionBody`.

**Recoverable errors.** A handler that reads a state change should throw a recoverable error if a _successful_
transaction doesn't have the one it expects — that signals the consensus node accepted a transaction whose state
change is missing, not a legitimate empty case. `ClprCreateConnectorTransactionHandler` and
`ClprDeleteConnectorTransactionHandler` read no state change at all.

### 3. Block Stream Transformers and `RecordItem` Extensions

Following the existing `importer/src/main/java/org/hiero/mirror/importer/downloader/block/transformer/` pattern
(`AbstractBlockTransactionTransformer`, one `@Named` subclass per `TransactionType` needing enrichment), these
transformers populate the `ClprContext` fields listed in [Architecture](#architecture) point 2:

- `ClprCreateChannelTransformer`/`ClprDeleteChannelTransformer` (via `AbstractClprChannelTransformer`) — copy the
  `clpr_channel_value` state change for the Channel id on the transaction body into `clprChannels`. For
  `ClprCreateChannel` it is the complete `ClprChannel` object `ClprCreateChannelHandler` builds; for
  `ClprDeleteChannel` it is the resulting `CLOSING`/`DRAINED`/`CLOSED` status and queue state.
- `ClprCreateConnectorTransformer` — copies the `clpr_connector_value` state change for the transaction's
  `(channel_id, connector_id)` into `clprConnectors`.
- `ClprUpdateLedgerConfigurationTransformer` — copies the `clpr_ledger_configuration_value` singleton state change into
  `clprLedgerConfigurationUpdate`, since `chain_id`/`protocol_version` always reflect existing state regardless of
  what's submitted and `initial_trust_anchor`/`initial_trust_anchor_id` are never on the transaction body.
- `ClprMaintenanceTransformer` — copies whichever of `clpr_ledger_configuration_value`/`clpr_endpoint_manifest_value`
  is present into `clprLedgerConfigurationUpdate`/`clprEndpointManifestUpdate` (a single `ClprMaintenance` only carries
  the singleton(s) that actually changed, see [Architecture](#architecture) point 5).

`ClprSubmitBundle` and `sendMessage` need no dedicated transformer: `AbstractBlockTransactionTransformer` populates
`clprChannels`, `clprConnectors`, `clprConnectorsRemoved` and `clprMessages` for every successful, non-nested
transaction that has CLPR state changes. `ClprDeleteConnector` falls back to `DefaultTransformer`.

### 4. Entity Listener Enhancement

Add to `importer/src/main/java/org/hiero/mirror/importer/parser/record/entity/EntityListener.java`, following the
existing `default void onX(X x) {}` pattern:

- `onClprChannel(ClprChannel)`
- `onClprConnector(ClprConnector)`
- `onClprEndpointManifest(ClprEndpointManifest)`
- `onClprLedgerConfiguration(ClprLedgerConfiguration)`
- `onClprMaintenance(ClprMaintenance)`
- `onClprMessage(ClprMessage)`

All are gated by `hiero.mirror.importer.parser.record.entity.persist.clpr`.

### 5. Repository Classes

New repositories:

- `ClprChannelRepository`
- `ClprChannelHistoryRepository`
- `ClprConnectorRepository`
- `ClprConnectorHistoryRepository`
- `ClprLedgerConfigurationRepository`
- `ClprEndpointManifestRepository`
- `ClprMaintenanceRepository`
- `ClprMessageRepository`
- `ClprMessageLookupRepository`

## REST API Implementation

Scoped to five read APIs, following existing `rest-java` conventions (paginated and filterable, except the two single-object APIs below):

1. Channels
2. Messages per channel
3. Connectors
4. Ledger configuration
5. Endpoint manifest

Ledger configuration and endpoint manifest change rarely (admin-updated or reconciled, not per-transaction). Only
one of each is in effect at a time, so both APIs return a single object — the latest, or with `timestamp`, the latest
within that range — rather than a paginated list. Neither has any filter beyond `timestamp`, since neither table
has any other queryable dimension worth exposing yet.

### 1. Channels API

```
GET /api/v1/clpr/channels
```

`chain_id` is not filterable, for now: `chain_id` isn't the distribution column in `v2`, so a `chain.id` filter
would need to scatter-gather across every shard regardless of how it's exposed (see
[Scalability Requirements](#2-scalability-requirements)). Rather than ship that cost now, this design defers
`chain.id` filtering until there's a concrete need for it — `chain_id` is still returned on every Channel, just not
queryable yet.

When `channel.id` is also supplied, `timestamp` means "as of" instead of "filter/paginate": the query unions
`clpr_channel`/`clpr_channel_history`, filtering each side on `timestamp_range &&` the requested range (built the
same way `rest/accounts.js`'s `getOneAccount`/`buildTimestampRangeQuery` does for `GET /api/v1/accounts/{id}?timestamp=X`
— `eq:` becomes the half-open range `(null, value]`), then `order by timestamp_range desc limit 1` to pick the
version in effect at that time. Without `channel.id`, `timestamp` keeps its list meaning below — this dual pattern
isn't extended to a multi-row "every Channel as of X" reconstruction, since no precedent for that exists in this
codebase today.

Without `channel.id`, results are paginated by `created_timestamp`, which is unique per Channel since each comes from a
different `ClprCreateChannel` transaction. In `v2` this query scatter-gathers across shards. `channel.id` matches one
Channel and returns no next link.

Response format:

```json
{
  "channels": [
    {
      "acked_message_id": 47,
      "chain_id": "eip155:1",
      "channel_context": "0x1a2b3c...0000016e",
      "channel_id": "0x1a2b3c...",
      "config_proof_bytes": "0x1122...",
      "created_timestamp": "1726874200.000000000",
      "endpoint_manifest": {
        "endpoints": [
          {
            "service_endpoint": { "ip_address": "10.0.0.5", "port": 50211 }
          }
        ],
        "version": 3
      },
      "endpoint_manifest_proof_bytes": "0x3344...",
      "endpoint_manifest_proof_timestamp": "1726874250.000000000",
      "endpoint_manifest_version": 3,
      "last_config_timestamp": "1726874345.123456789",
      "next_message_id": 48,
      "peer_config_timestamp": "1726874300.000000000",
      "peer_manifest_recovered": false,
      "peer_throttles": {
        "max_gas_per_message": 15000000,
        "max_local_endpoints": 39,
        "max_message_payload_bytes": 8192,
        "max_messages_per_bundle": 100,
        "max_peer_endpoints": 39,
        "max_queue_depth": 1000,
        "max_sync_bytes": 4194304
      },
      "peer_verifier": "0x55aabb...",
      "received_message_id": 52,
      "received_running_hash": "0xbb22...",
      "salt": "0x7ab3f1...",
      "sent_running_hash": "0xaa11...",
      "status": "ACTIVE",
      "timestamp": {
        "from": "1726874345.123456789",
        "to": null
      },
      "trust_anchor": "0x3344...",
      "trust_anchor_id": "0x9f8e...",
      "verifier_contract_id": "0.0.456",
      "verifier_fingerprint": "0x55aabb..."
    }
  ],
  "links": {
    "next": "/api/v1/clpr/channels?timestamp=lt:1726874345.123456789&limit=1"
  }
}
```

#### Query Parameters

| Parameter    | Type    | Description                                                                                                                     | Default | Validation                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                  |
| ------------ | ------- | ------------------------------------------------------------------------------------------------------------------------------- | ------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `channel.id` | string  | Filter by `channel_id`                                                                                                          | none    | Supports `eq:` only — `channel_id` is opaque and non-sequential, so it isn't used for pagination; `channel_id` is this table's primary key, so `eq:` is a direct, shard-local lookup                                                                                                                                                                                                                                                                                                                        |
| `status`     | string  | Filter by Channel status; when omitted, Channels in every status are returned                                                   | none    | Supports `eq:` only; one of `ACTIVE`, `PAUSED`, `CLOSING`, `DRAINED`, `CLOSED`                                                                                                                                                                                                                                                                                                                                                                                                                              |
| `timestamp`  | string  | Filter/paginate by `created_timestamp`; with `channel.id`, instead reconstruct that Channel's state as of this time (see above) | none    | Supports `eq:`, `gt:`, `gte:`, `lt:`, `lte:`; seconds.nanoseconds format; sole sort/pagination key, since `created_timestamp` is a `ClprCompleteChannel` consensus timestamp and is therefore unique per Channel; combined range must not exceed the configured max window (following this codebase's `maxTransactionsTimestampRangeNs`-style convention, e.g. 30 days) — this query scatter-gathers in `v2` whenever `channel.id` is omitted (see [Scalability Requirements](#2-scalability-requirements)) |
| `limit`      | integer | Maximum number of Channels to return                                                                                            | `25`    | Must be between 1 and 100                                                                                                                                                                                                                                                                                                                                                                                                                                                                                   |
| `order`      | string  | Sort order for results                                                                                                          | `desc`  | Must be either `asc` or `desc`                                                                                                                                                                                                                                                                                                                                                                                                                                                                              |

**Examples:**

- `/api/v1/clpr/channels` — Get all Channels in every status, across every chain, newest first
- `/api/v1/clpr/channels?status=eq:ACTIVE&limit=10` — Get first 10 active Channels across every chain
- `/api/v1/clpr/channels?channel.id=eq:0x1a2b3c...` — Get a specific Channel by id directly, shard-local
- `/api/v1/clpr/channels?channel.id=eq:0x1a2b3c...&timestamp=eq:1726874300.000000000` — Get that Channel's state as
  of a past consensus timestamp

### 2. Messages per Channel API

```
GET /api/v1/clpr/channels/{channelId}/messages
```

`channelId` is required in the path, keeping the query shard-local via `channel_id` (`clpr_message` is hash-distributed
by that column in `v2`); `connector.id` is an optional filter on top of it. When `connector.id` is supplied, only
`DATA` messages can ever match, since Response and Control Messages both have `connector_id = null`.

Messages are read and paginated by `message.id`, not by timestamp. A message id is unique and increasing within a
channel, shared by every message type and connector, so a page boundary is exact and there is no tie breaker to
manage, even though messages dispatched by one bundle share a `consensus_timestamp`. There is no `timestamp` or `type`
parameter, but every row still returns its `timestamp`. `clpr_message` is time-partitioned by `consensus_timestamp`, and
a message id carries no partition key, so the service reads `clpr_message_lookup` first to choose the partitions that
can hold the requested ids and bounds the query to them, rather than scanning every partition (see
[Message Queue](#4-message-queue-append-only)).

Response format:

```json
{
  "messages": [
    {
      "channel_id": "0x1a2b3c...",
      "connector_id": "0x4d5e6f...",
      "message_data": "0xdeadbeef",
      "message_id": 5,
      "reply_status": null,
      "reply_to_message_id": null,
      "running_hash": "0xaa11...",
      "sender": "0x4d5e6f...",
      "target_application": "0x7788...",
      "timestamp": "1726874345.123456789",
      "type": "DATA"
    }
  ],
  "links": {
    "next": "/api/v1/clpr/channels/0x1a2b3c.../messages?message.id=lt:5&limit=1"
  }
}
```

`connector_id` is `null` for Control and Response Messages (see
[Database Schema Design](#database-schema-design)).

Payload bytes (`message_data`) are returned opaque/hex-encoded per the [Non-Goals](#non-goals) above.

#### Query Parameters

| Parameter      | Type    | Description                                                                                                 | Default | Validation                                                                                                                                                                                                      |
| -------------- | ------- | ----------------------------------------------------------------------------------------------------------- | ------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `connector.id` | string  | Filter by `connector_id`                                                                                    | none    | Supports `eq:` only — `connector_id` is opaque and non-sequential, so it isn't used for pagination; only `DATA` messages can ever match, since Response and Control rows have `connector_id = null` (see above) |
| `message.id`   | integer | Filter/paginate by `message_id` — sole sort/pagination key, served by `clpr_message__channel_id_message_id` | none    | Supports `gt:`, `gte:`, `lt:`, `lte:`, at most one lower and one upper bound; a lower bound above the upper bound is rejected                                                                                   |
| `limit`        | integer | Maximum number of messages to return                                                                        | `25`    | Must be between 1 and 100                                                                                                                                                                                       |
| `order`        | string  | Sort order for results                                                                                      | `desc`  | Must be either `asc` or `desc`                                                                                                                                                                                  |

`connector.id` is a direct, selective lookup — it pins the query to `clpr_message__channel_id_connector_id_message_id`,
which only holds `DATA` messages. A connector's message ids are sparse within its channel's, so the service uses the
connector's rows in `clpr_message_lookup`, with their message counts, to choose how many partitions to read to fill a
page. The count covers a whole partition, so it is only trusted for partitions that lie entirely inside the requested
`message.id` range. A partition the range cuts into isn't counted toward filling the page, since its count can
include messages outside the range, so a reader that comes up short continues with the next partition.

**Examples:**

- `/api/v1/clpr/channels/0x1a2b3c.../messages?limit=10` — Get the 10 newest messages on a Channel
- `/api/v1/clpr/channels/0x1a2b3c.../messages?message.id=lt:100&limit=10` — Get the 10 messages before message 100
- `/api/v1/clpr/channels/0x1a2b3c.../messages?connector.id=eq:0x4d5e6f...` — Get the newest messages handled by a specific Connector
- `/api/v1/clpr/channels/0x1a2b3c.../messages?connector.id=eq:0x4d5e6f...&message.id=gte:50&order=asc&limit=10` — Get 10 of a Connector's messages from message 50 onward

### 3. Connectors API

```
GET /api/v1/clpr/channels/{channelId}/connectors
```

`channelId` is required in the path, keeping every query shard-local via `channel_id` (same as
[Messages per Channel](#2-messages-per-channel-api)) — there's no cross-Channel listing. Deleted Connectors are
returned with `deleted: true`.

When `connector.id` is also supplied — together with `channelId` they uniquely identify a row — `timestamp`
means "as of" instead of "filter/paginate", built the same way as [Channels](#1-channels-api) above. Without
`connector.id`, `timestamp` keeps its list meaning below.

Response format:

```json
{
  "connectors": [
    {
      "admin_key": {
        "_type": "ED25519",
        "key": "302a300506032b6570032100e5b2…"
      },
      "channel_id": "0x1a2b3c...",
      "connector_contract_id": "0.0.789",
      "connector_id": "0x4d5e6f...",
      "created_timestamp": "1726874345.123456789",
      "deleted": false,
      "identity_key": "0x04a1b2c3...",
      "in_flight_message_count": 2,
      "locked_stake": "100000000",
      "salt": "0x0000000000000000000000000000000000000000000000000000000000000001",
      "slash_count": 0,
      "stake_recipient_id": null,
      "timestamp": {
        "from": "1726874345.123456789",
        "to": null
      }
    }
  ],
  "links": {
    "next": "/api/v1/clpr/channels/0x1a2b3c.../connectors?timestamp=lt:1726874345.123456789&limit=1"
  }
}
```

#### Query Parameters

| Parameter      | Type    | Description                                                                                                                         | Default | Validation                                                                                                            |
| -------------- | ------- | ----------------------------------------------------------------------------------------------------------------------------------- | ------- | --------------------------------------------------------------------------------------------------------------------- |
| `connector.id` | string  | Filter by `connector_id`                                                                                                            | none    | Supports `eq:` only                                                                                                   |
| `timestamp`    | string  | Filter/paginate by `created_timestamp`; with `connector.id`, instead reconstruct that Connector's state as of this time (see above) | none    | Supports `eq:`, `gt:`, `gte:`, `lt:`, `lte:`; combined range must not exceed the configured max window (e.g. 30 days) |
| `limit`        | integer | Maximum number of Connectors to return                                                                                              | `25`    | Must be between 1 and 100                                                                                             |
| `order`        | string  | Sort order for results                                                                                                              | `desc`  | Must be either `asc` or `desc`                                                                                        |

**Examples:**

- `/api/v1/clpr/channels/0x1a2b3c.../connectors` — Get all Connectors on a Channel, newest first
- `/api/v1/clpr/channels/0x1a2b3c.../connectors?limit=10` — Get first 10 Connectors on a Channel
- `/api/v1/clpr/channels/0x1a2b3c.../connectors?connector.id=eq:0x4d5e6f...` — Get a specific Connector by id
- `/api/v1/clpr/channels/0x1a2b3c.../connectors?connector.id=eq:0x4d5e6f...&timestamp=eq:1726874300.000000000` — Get
  that Connector's state as of a past consensus timestamp

### 4. Ledger Configuration API

```
GET /api/v1/clpr/configuration
```

Only one ledger configuration is in effect at a time, so this returns a single configuration object.
Plain, undistributed, append-only table (see [Database Schema Design](#database-schema-design)).
Without `timestamp`, the latest row (highest `consensus_timestamp`) is returned. With `timestamp`, the latest row
whose `consensus_timestamp` falls within the requested range is returned, so a single upper bound (`lte:`/`eq:`) gives
the configuration in effect at that time. Returns `404` if no configuration exists in the range.

Response format:

```json
{
  "chain_id": "eip155:1",
  "configuration_timestamp": "1726874340.000000000",
  "consensus_timestamp": "1726874345.123456789",
  "initial_trust_anchor": "0x3344...",
  "initial_trust_anchor_id": "0x9f8e...",
  "protocol_version": 1,
  "service_address": "0x000000000000000000000000000000000000016e",
  "throttles": {
    "max_gas_per_message": 15000000,
    "max_local_endpoints": 39,
    "max_message_payload_bytes": 65536,
    "max_messages_per_bundle": 1000,
    "max_peer_endpoints": 39,
    "max_queue_depth": 10000,
    "max_sync_bytes": 4194304
  }
}
```

#### Query Parameters

| Parameter   | Type   | Description                                       | Default | Validation                                                                                                                |
| ----------- | ------ | ------------------------------------------------- | ------- | ------------------------------------------------------------------------------------------------------------------------- |
| `timestamp` | string | Return the latest configuration within this range | latest  | Supports `eq:`, `gt:`, `gte:`, `lt:`, `lte:`; seconds.nanoseconds format; at most 2 values, which must form a valid range |

**Examples:**

- `/api/v1/clpr/configuration` — Get the current configuration
- `/api/v1/clpr/configuration?timestamp=lte:1726874300.000000000` — Get the configuration in effect at a past time
- `/api/v1/clpr/configuration?timestamp=gte:1726870000.000000000&timestamp=lt:1726874300.000000000` — Get the latest
  configuration set within a bounded time window

### 5. Endpoint Manifest API

```
GET /api/v1/clpr/endpoint-manifest
```

Only one endpoint manifest is active on the network at a time, so this returns a single manifest object.
Plain, undistributed, append-only table (see [Database Schema Design](#database-schema-design)).
Without `timestamp`, the latest row (highest `consensus_timestamp`) is returned. With `timestamp`, the latest row
whose `consensus_timestamp` falls within the requested range is returned, so a single upper bound (`lte:`/`eq:`) gives
the manifest in effect at that time. Returns `404` if no manifest exists in the range.

Response format:

```json
{
  "consensus_timestamp": "1726874345.123456789",
  "endpoints": [
    {
      "service_endpoint": { "ip_address": "10.0.0.5", "port": 50211 }
    }
  ],
  "service_address": "0x000000000000000000000000000000000000016e",
  "version": 3
}
```

#### Query Parameters

| Parameter   | Type   | Description                                  | Default | Validation                                                                                                                |
| ----------- | ------ | -------------------------------------------- | ------- | ------------------------------------------------------------------------------------------------------------------------- |
| `timestamp` | string | Return the latest manifest within this range | latest  | Supports `eq:`, `gt:`, `gte:`, `lt:`, `lte:`; seconds.nanoseconds format; at most 2 values, which must form a valid range |

**Examples:**

- `/api/v1/clpr/endpoint-manifest` — Get the current manifest
- `/api/v1/clpr/endpoint-manifest?timestamp=lte:1726874300.000000000` — Get the manifest in effect at a past time
- `/api/v1/clpr/endpoint-manifest?timestamp=gte:1726870000.000000000&timestamp=lt:1726874300.000000000` — Get the latest
  manifest set within a bounded time window

## Testing Strategy

### 1. Unit Tests

- `TransactionHandler` tests per CLPR transaction type, covering success and failure record items.
- Domain object round-trip tests (`ClprChannel`, `ClprConnector`, `ClprMessage` builders/history transitions).
- `BlockTransactionTransformer` tests verifying verifier-derived fields (`trust_anchor`, `channel_context`,
  dispatched message contents) are picked up correctly from `StateChangeContext` rather than guessed from the
  transaction body.

### 2. Integration Tests

- Full Channel lifecycle: `createChannel` → `submitBundle` (multiple) → `deleteChannel` → drain to `CLOSED`, asserting
  `clpr_channel`/`clpr_channel_history` rows at each transition.
- Full Connector lifecycle: `createConnector` → message dispatch affecting `in_flight_message_count`/`slash_count` →
  `deleteConnector`.
- Connector ban path: repeated slashing until the Connector is removed from state, asserting
  `clpr_connector.deleted = true` with `stake_recipient_id IS NULL` (distinguishing it from a voluntary
  `deleteConnector`, see [Domain Models](#1-domain-models)).
- Database migration tests for the new tables, including the `v2` Citus distribution calls and `clpr_message`'s
  time-partitioning (manual in `v1`, Citus-managed in `v2`; see [Database Schema Design](#database-schema-design)).

### 3. Acceptance Tests

Gated on CLPR actually being enabled and testable against a live/dev network with a deployed verifier (e.g. a
Hiero-to-Hiero test verifier):

```gherkin
Feature: CLPR Channel and Connector Lifecycle

  Scenario: Channel lifecycle through the mirror node
    Given I create a CLPR channel with a valid verifier and peer proof
    And the mirror node processes the transaction
    Then I query mirror node REST API for the transaction and it reports the create transaction
    And I query mirror node REST API for the channel and it reports status "ACTIVE"
    When I submit a bundle containing one data message
    And the mirror node processes the transactions
    Then I query mirror node REST API for the channel's messages and receive 2 entries (data + response)
    When I delete the channel and it drains to CLOSED
    Then I query mirror node REST API for the channel and it reports status "CLOSED"
```

### 4. k6 Tests

Add all five REST read endpoints from [REST API Implementation](#rest-api-implementation) to the k6 test suite:
Channels, Messages per Channel, Connectors, Ledger Configuration, and
Endpoint Manifest.

Staging environment needs, to exercise every endpoint variant:

- At least one `ACTIVE` Channel with Connectors and messages of all three types (Data, Response, Control), so
  Messages per Channel (plain and `connector.id`-filtered) and Connectors have real rows to page through.
- At least one Channel in a non-`ACTIVE` status, to exercise `status`-filtered queries on Channels.
- At least one Channel and one Connector with a `clpr_channel_history`/`clpr_connector_history` row (a prior status
  change), to exercise the `channel.id`/`connector.id` + `timestamp` as-of lookup.

This covers REST read-path load testing only; importer-side ingestion throughput is covered separately by
[Monitor](#monitor).

## Migration Strategy

Since CLPR introduces brand-new transaction types with no prior data and mirror-node support ships in lockstep with
the consensus-node release that enables CLPR, there is no phased rollout or backward-compatibility concern (no
feature flag, no mixed-version gating) — only the schema migrations needed to create the new tables.

### 1. Database Migrations

- New Flyway migrations under `importer/src/main/resources/db/migration/{v1,v2}` for
  `clpr_channel(_history)`, `clpr_connector(_history)`, `clpr_ledger_configuration`, `clpr_endpoint_manifest`,
  `clpr_maintenance`, `clpr_message` and `clpr_message_lookup`, following the append-only migration convention (never
  edit a merged migration).
- The `v2` (Citus) migrations include the `create_distributed_table` calls specified in
  [Database Schema Design](#database-schema-design) for `clpr_channel(_history)`, `clpr_connector(_history)`,
  `clpr_message` and `clpr_message_lookup`; `clpr_ledger_configuration`, `clpr_endpoint_manifest` and
  `clpr_maintenance` stay plain, undistributed tables in both profiles. `clpr_message` is
  `partition by range (consensus_timestamp)` and time-partitioned in both `v1` and `v2` — `v2` registers partitions via
  `create_time_partitions`; `v1` uses its own stored procedure, since no Citus helper is available there.
- Add `call create_time_partition_for_table('clpr_message', 6000000);` to `create_mirror_node_time_partitions()` in
  `R__time_partition_maintenance.sql`.

### 2. Performance Considerations

- `ClprSubmitBundle` can enqueue up to `MaxMessagesPerBundle` messages per transaction — batch-insert
  `clpr_message` rows within a single `RecordItem`'s processing rather than issuing one insert per message.
- The message table has no natural TTL/archival policy defined by the protocol; large, long-lived Channels could
  accumulate very large `clpr_message` tables regardless of deployment profile, so `clpr_message` is
  time-partitioned by `consensus_timestamp` in both `v1` and `v2` — decided now, in the initial schema, rather than
  deferred (see [Message Queue](#4-message-queue-append-only)).

## Monitoring

### Logging

- Log CLPR transaction processing at the same level as other transaction types; log a `WARN` if a
  `BlockTransactionTransformer` finds no matching state change for a successful CLPR transaction that requires
  verifier-derived enrichment, since this would indicate either a mirror-node bug or an unexpected consensus-node
  behavior change.
- Log rejected/unrecognized CLPR `TransactionBody` cases (e.g. a future protocol version's new Control Message
  variant) rather than silently dropping them, mirroring the HIP's own "MUST reject rather than skip" philosophy
  for forward compatibility.

## Monitor

The `monitor` module generates synthetic transactions against a live network for load/throughput testing (e.g.
10k+ TPS scenarios) and verifies they round-trip through the mirror node. CLPR support here follows the existing
`TransactionSupplier` pattern (`monitor/src/main/java/org/hiero/mirror/monitor/publish/transaction/`) used for every
other transaction type — but with one real blocker worth flagging now rather than discovering later.

### Blocked on SDK support

CLPR is not supported in the Hiero Java SDK —
no typed transaction classes exist for it, which every existing `TransactionSupplier` relies on. This is a
dependency for whoever picks up the follow-up task, not something this design resolves on its own.

### Supplier design (once unblocked)

Each CLPR transaction type worth load-testing gets its own `TransactionSupplier` implementation under a new
`publish/transaction/clpr/` package — a `@Data` POJO with `jakarta.validation`-annotated config fields and a `get()`
method returning the built SDK transaction — plus a new entry in the `TransactionType` enum (e.g.
`CLPR_CREATE_CHANNEL(ClprCreateChannelTransactionSupplier::new)`), so it can be selected by name in a
`hiero.mirror.monitor.publish.scenarios.<name>` YAML entry (`type`, `tps`, `properties`) — the same configuration
shape every other scenario already uses.

A Channel and a Connector are each created by a single transaction (`ClprCreateChannel`, `ClprCreateConnector`), so no
supplier needs to hold state produced by another supplier; a Connector or bundle scenario only needs the id of an
existing Channel.

### Round-trip verification needs no new code

`RestSubscriber` (`monitor/src/main/java/org/hiero/mirror/monitor/subscribe/rest/RestSubscriber.java`) already
verifies round-trip ingestion generically, by polling the mirror node's `GET /api/v1/transactions/{transactionId}`
for any transaction type until it appears. Since every CLPR transaction gets a standard `TransactionID` and is
persisted to the generic `transaction` table by the normal importer pipeline (see
[Transaction Handlers](#2-transaction-handlers)) regardless of its CLPR-specific tables, this existing,
transaction-type-agnostic mechanism works for CLPR with no monitor-side changes — only the supplier (publish) side
needs new code.

## Non-Functional Requirements

### 1. Performance Requirements

- CLPR transaction ingestion must not add disproportionate per-transaction overhead relative to other native
  services already processed at consensus-node peak TPS.
- Read APIs for Channel/Connector/message queries should target a p95 latency under 500ms, consistent with
  comparable existing REST endpoints.

### 2. Scalability Requirements

- `clpr_message` must support efficient pagination by `(channel_id, message_id)` for Channels that
  accumulate a large message history — via time-partitioning plus partition selection from `clpr_message_lookup`, not
  an unbounded partition scan (see [Message Queue](#4-message-queue-append-only)).
- Per the Citus (`v2`) distribution strategy in [Database Schema Design](#database-schema-design), `Messages per
Channel` and `Connectors` (both require `channelId` in the path) are always shard-local. `Channels` is
  shard-local only when filtered by `channel.id` (see [Channels API](#1-channels-api)); `chain.id` isn't queryable
  yet, so filtering `Channels` by peer chain remains out of scope until that's revisited (see
  [Channels API](#1-channels-api)).

### 3. Reliability Requirements

- CLPR ingestion must maintain the same reliability guarantees (no dropped/duplicated records, no partial-commit
  states) as existing transaction and state-change processing.
- Because several fields are sourced from block-stream state changes rather than the transaction body, ingestion
  must fail loudly (not silently persist incomplete rows) if an expected state change is missing for a successful
  CLPR transaction.

## Proposed Follow-up Implementation Tasks

**These are proposals only — no GitHub issues have been created.** Scoping, sequencing, and milestone assignment
are still to be decided.

1. **DB schema migration for CLPR tables.** Flyway migrations (`v1` and `v2`) for
   `clpr_channel(_history)`, `clpr_connector(_history)`, `clpr_ledger_configuration`, `clpr_endpoint_manifest`,
   `clpr_maintenance`, `clpr_message` and `clpr_message_lookup`, including the `v2` Citus
   `create_distributed_table` calls from [Database Schema Design](#database-schema-design) for
   `clpr_channel(_history)`, `clpr_connector(_history)`, `clpr_message` and `clpr_message_lookup` — every other table
   in this list stays plain, undistributed in both profiles. `clpr_message`, `clpr_ledger_configuration`,
   `clpr_endpoint_manifest` and `clpr_maintenance` are append-only, no-history-pair tables, unlike the rest;
   `clpr_message` additionally differs by being time-partitioned by `consensus_timestamp` in both profiles (see
   [Message Queue](#4-message-queue-append-only)) and is the highest-volume table; includes updating
   `R__time_partition_maintenance.sql` to cover it.
2. **Importer: Channel lifecycle transaction handlers and transformers.** `ClprCreateChannel`, `ClprDeleteChannel`
   handlers plus the `ClprCreateChannelTransformer`/`ClprDeleteChannelTransformer`.
3. **Importer: Connector lifecycle transaction handlers.** `ClprCreateConnector`, `ClprDeleteConnector` handlers plus
   `ClprCreateConnectorTransformer` for the Connector state change.
4. **Importer: bundle/message ingestion.** `ClprStateChangeHandler`, which expands a bundle's verifier-dispatched
   messages into `clpr_message` rows and patches the Channel and Connectors; depends on (1) and (2).
5. **Importer: ledger configuration and endpoint manifest ingestion.** `ClprStateChangeHandler` plus
   `ClprUpdateLedgerConfigurationTransformer` for the immutable `chain_id`/`protocol_version` fields, plus
   `ClprMaintenanceTransactionHandler`/`ClprMaintenanceTransformer` for both singletons' first row and the endpoint
   manifest's ongoing reconciliation updates.
6. **REST API: the five read endpoints scoped in [REST API Implementation](#rest-api-implementation)** — Channels,
   Messages per channel, Connectors, Ledger configuration, and Endpoint
   manifest — including k6 test coverage for each (see [k6 Tests](#4-k6-tests)).
7. **Acceptance tests for the CLPR Channel/Connector lifecycle**, gated on a working verifier and a
   CLPR-enabled test network being available to the acceptance suite.
8. **Monitor support** for synthetic CLPR transaction generation and 10k+ TPS load testing — see
   [Monitor](#monitor). Blocked on Hiero Java SDK CLPR support (or a raw-protobuf workaround) landing first.
