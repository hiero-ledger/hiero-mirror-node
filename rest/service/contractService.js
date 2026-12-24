// SPDX-License-Identifier: Apache-2.0

import isEmpty from 'lodash/isEmpty';
import range from 'lodash/range';

import BaseService from './baseService';
import config, {getResponseLimit} from '../config';
import {getTransactionHash} from '../transactionHash';
import {
  filterKeys,
  MAX_LONG,
  MIN_LONG,
  orderFilterValues,
  SYNTHETIC_NFT_SERIAL_TOPIC3,
  TRANSFER_EVENT_TOPIC0,
} from '../constants';
import EntityId from '../entityId';
import {OrderSpec} from '../sql';
import {
  ContractAction,
  ContractLog,
  ContractResult,
  ContractState,
  ContractStateChange,
  ContractTransactionHash,
  Entity,
  EthereumTransaction,
  TransactionResult,
} from '../model';
import ContractTransaction from '../model/contractTransaction';
import {RecordFileService} from './index';
const {default: defaultLimit} = getResponseLimit();
const contractLogsFields = `${ContractLog.getFullName(ContractLog.BLOOM)},
${ContractLog.getFullName(ContractLog.CONTRACT_ID)},
${ContractLog.getFullName(ContractLog.CONSENSUS_TIMESTAMP)},
${ContractLog.getFullName(ContractLog.DATA)},
${ContractLog.getFullName(ContractLog.INDEX)},
${ContractLog.getFullName(ContractLog.ROOT_CONTRACT_ID)},
${ContractLog.getFullName(ContractLog.TOPIC0)},
${ContractLog.getFullName(ContractLog.TOPIC1)},
${ContractLog.getFullName(ContractLog.TOPIC2)},
${ContractLog.getFullName(ContractLog.TOPIC3)},
${ContractLog.getFullName(ContractLog.TRANSACTION_HASH)},
${ContractLog.getFullName(ContractLog.TRANSACTION_INDEX)}
`;

const contractResultsFields = `${ContractResult.getFullName(ContractResult.AMOUNT)},
${ContractResult.getFullName(ContractResult.BLOOM)},
${ContractResult.getFullName(ContractResult.CALL_RESULT)},
${ContractResult.getFullName(ContractResult.CHILD)},
${ContractResult.getFullName(ContractResult.CONSENSUS_TIMESTAMP)},
${ContractResult.getFullName(ContractResult.CONTRACT_ID)},
${ContractResult.getFullName(ContractResult.CREATED_CONTRACT_IDS)},
${ContractResult.getFullName(ContractResult.ERROR_MESSAGE)},
${ContractResult.getFullName(ContractResult.FAILED_INITCODE)},
${ContractResult.getFullName(ContractResult.FUNCTION_PARAMETERS)},
case when ${ContractResult.getFullName(ContractResult.SENDER_ID)} is null
then ${ContractResult.getFullName(ContractResult.FUNCTION_RESULT)}
else '' end as ${ContractResult.FUNCTION_RESULT},
${ContractResult.getFullName(ContractResult.GAS_CONSUMED)},
${ContractResult.getFullName(ContractResult.GAS_LIMIT)},
${ContractResult.getFullName(ContractResult.GAS_USED)},
${ContractResult.getFullName(ContractResult.PAYER_ACCOUNT_ID)},
${ContractResult.getFullName(ContractResult.SENDER_ID)},
${ContractResult.getFullName(ContractResult.TRANSACTION_HASH)},
${ContractResult.getFullName(ContractResult.TRANSACTION_INDEX)},
${ContractResult.getFullName(ContractResult.TRANSACTION_NONCE)},
${ContractResult.getFullName(ContractResult.TRANSACTION_RESULT)}
`;
const successTransactionResult = TransactionResult.getProtoId('SUCCESS');

/**
 * Contract retrieval business logic
 */
class ContractService extends BaseService {
  static entityCTE = ` ${Entity.tableName} as (
    select ${Entity.EVM_ADDRESS}, ${Entity.ID} from ${Entity.tableName}
  ) `;

  static contractResultsWithEvmAddressQuery = `
    select
      ${contractResultsFields},
      coalesce(${Entity.getFullName(Entity.EVM_ADDRESS)},'') as ${Entity.EVM_ADDRESS}
    from ${ContractResult.tableName} ${ContractResult.tableAlias}
    `;

  static joinContractResultWithEvmAddress = `
      left join ${Entity.tableName} ${Entity.tableAlias}
      on ${Entity.getFullName(Entity.ID)} = ${ContractResult.getFullName(ContractResult.CONTRACT_ID)}
   `;

  static contractStateChangesQuery = `
    with ${ContractService.entityCTE}
    select ${ContractStateChange.CONSENSUS_TIMESTAMP},
           ${ContractStateChange.CONTRACT_ID},
           ${ContractStateChange.PAYER_ACCOUNT_ID},
           ${ContractStateChange.SLOT},
           ${ContractStateChange.VALUE_READ},
           ${ContractStateChange.VALUE_WRITTEN},
           coalesce(${Entity.getFullName(Entity.EVM_ADDRESS)},'') as ${Entity.EVM_ADDRESS}
    from ${ContractStateChange.tableName} ${ContractStateChange.tableAlias}
    left join ${Entity.tableName} ${Entity.tableAlias}
      on ${Entity.getFullName(Entity.ID)} = ${ContractStateChange.getFullName(ContractStateChange.CONTRACT_ID)}
    `;

  static contractStateQuery = `
    with ${ContractService.entityCTE}
    select ${ContractState.MODIFIED_TIMESTAMP},
           ${ContractState.CONTRACT_ID},
           ${ContractState.SLOT},
           ${ContractState.VALUE},
           coalesce(${Entity.getFullName(Entity.EVM_ADDRESS)},'') as ${Entity.EVM_ADDRESS}
    from ${ContractState.tableName} ${ContractState.tableAlias}
    left join ${Entity.tableName} ${Entity.tableAlias}
      on ${Entity.getFullName(Entity.ID)} = ${ContractState.getFullName(ContractState.CONTRACT_ID)}
    `;

  static contractStateTimestampQuery = `
      with ${ContractService.entityCTE}
      select DISTINCT on (${ContractStateChange.SLOT}) 
            ${ContractStateChange.CONTRACT_ID},
            ${ContractStateChange.SLOT},
            ${Entity.EVM_ADDRESS},
            coalesce(${ContractStateChange.VALUE_WRITTEN}, ${ContractStateChange.VALUE_READ}) as ${ContractState.VALUE},
            ${ContractStateChange.CONSENSUS_TIMESTAMP} as ${ContractState.MODIFIED_TIMESTAMP}
      from ${ContractStateChange.tableName} ${ContractStateChange.tableAlias}
      left join ${Entity.tableName} ${Entity.tableAlias}
        on ${Entity.getFullName(Entity.ID)} = ${ContractStateChange.getFullName(ContractStateChange.CONTRACT_ID)}
    `;

  static contractLogsWithEvmAddressQuery = `
    with ${ContractService.entityCTE}
    select
      ${contractLogsFields},
      ${Entity.getFullName(Entity.EVM_ADDRESS)} as ${Entity.EVM_ADDRESS}
    from ${ContractLog.tableName} ${ContractLog.tableAlias}
      left join ${Entity.tableName} ${Entity.tableAlias}
      on ${Entity.getFullName(Entity.ID)} = ${ContractLog.getFullName(ContractLog.CONTRACT_ID)}
    `;

  static contractLogsExtendedQuery = `
    with  ${Entity.tableName} as (
      select ${Entity.EVM_ADDRESS}, ${Entity.ID}
      from ${Entity.tableName}
    )
    select ${contractLogsFields},
      ${Entity.EVM_ADDRESS}
    from ${ContractLog.tableName} ${ContractLog.tableAlias}
    left join ${Entity.tableName} ${Entity.tableAlias}
      on ${Entity.ID} = ${ContractLog.CONTRACT_ID}
  `;

  static contractIdByEvmAddressQuery = `
    select ${Entity.ID}
    from ${Entity.tableName} ${Entity.tableAlias}
    where ${Entity.DELETED} <> true and
      ${Entity.TYPE} in ('CONTRACT', 'ACCOUNT') and
      ${Entity.EVM_ADDRESS} = $1`;

  static contractActionsByConsensusTimestampQuery = `
    select ${ContractAction.CALLER},
           ${ContractAction.CALL_DEPTH},
           ${ContractAction.CALLER_TYPE},
           ${ContractAction.CALL_OPERATION_TYPE},
           ${ContractAction.CALL_TYPE},
           ${ContractAction.CALLER_TYPE},
           ${ContractAction.CONSENSUS_TIMESTAMP},
           ${ContractAction.GAS},
           ${ContractAction.GAS_USED},
           ${ContractAction.INDEX},
           ${ContractAction.INPUT},
           ${ContractAction.RECIPIENT_ACCOUNT},
           ${ContractAction.RECIPIENT_ADDRESS},
           ${ContractAction.RECIPIENT_CONTRACT},
           ${ContractAction.RESULT_DATA},
           ${ContractAction.RESULT_DATA_TYPE},
           ${ContractAction.VALUE}
    from ${ContractAction.tableName}
    where ${ContractAction.CONSENSUS_TIMESTAMP} = $1 and ${ContractAction.PAYER_ACCOUNT_ID} = $2`;

  static contractLogsPaginationColumns = {
    [filterKeys.TIMESTAMP]: ContractLog.CONSENSUS_TIMESTAMP,
    [filterKeys.INDEX]: ContractLog.INDEX,
  };

  static ethereumTransactionByPayerAndTimestampArrayQuery = `select
        ${EthereumTransaction.ACCESS_LIST},
        ${EthereumTransaction.AUTHORIZATION_LIST},
        encode(${EthereumTransaction.CHAIN_ID}, 'hex') ${EthereumTransaction.CHAIN_ID},
        ${EthereumTransaction.CONSENSUS_TIMESTAMP},
        encode(${EthereumTransaction.GAS_PRICE}, 'hex') ${EthereumTransaction.GAS_PRICE},
        encode(${EthereumTransaction.MAX_FEE_PER_GAS}, 'hex') ${EthereumTransaction.MAX_FEE_PER_GAS},
        encode(${EthereumTransaction.MAX_PRIORITY_FEE_PER_GAS}, 'hex') ${EthereumTransaction.MAX_PRIORITY_FEE_PER_GAS},
        ${EthereumTransaction.NONCE},
        encode(${EthereumTransaction.SIGNATURE_R}, 'hex') ${EthereumTransaction.SIGNATURE_R},
        encode(${EthereumTransaction.SIGNATURE_S}, 'hex') ${EthereumTransaction.SIGNATURE_S},
        ${EthereumTransaction.SIGNATURE_V},
        ${EthereumTransaction.TYPE},
        ${EthereumTransaction.RECOVERY_ID},
        encode(${EthereumTransaction.TO_ADDRESS}, 'hex') ${EthereumTransaction.TO_ADDRESS},
        encode(${EthereumTransaction.VALUE}, 'hex') ${EthereumTransaction.VALUE}
      from ${EthereumTransaction.tableName}
      where ${EthereumTransaction.PAYER_ACCOUNT_ID} = any($1)
        and ${EthereumTransaction.CONSENSUS_TIMESTAMP} = any($2)
        and ${EthereumTransaction.CONSENSUS_TIMESTAMP} >= $3
        and ${EthereumTransaction.CONSENSUS_TIMESTAMP} <= $4`;

  static involvedContractsQuery = `select ${ContractTransaction.PAYER_ACCOUNT_ID},
                                          ${ContractTransaction.ENTITY_ID},
                                          ${ContractTransaction.CONTRACT_IDS},
                                          ${ContractTransaction.CONSENSUS_TIMESTAMP}
                   from ${ContractTransaction.tableName}
                   where ${ContractTransaction.CONSENSUS_TIMESTAMP} = $1 and ${ContractTransaction.ENTITY_ID} = $2`;

  static ethereumTransactionsByHashQuery = `select * from ${ContractTransactionHash.tableName}
        where ${ContractTransactionHash.HASH} = $1
        order by (${ContractTransactionHash.TRANSACTION_RESULT} = ${successTransactionResult}) desc,
                 ${ContractTransactionHash.CONSENSUS_TIMESTAMP} desc`;

  // Given candidate consensus timestamps and their contract ids, returns the latest one whose result consumed gas
  // (positive gas_consumed), i.e. that actually executed, picking the latest when several executed. A pre-execution
  // failure such as WRONG_NONCE can still have a function result, so its gas_consumed is 0 rather than null.
  // contract_id is the citus distribution column of contract_result and equals contract_transaction_hash.entity_id
  // (see ContractResult.toContractTransactionHash), so constraining on it lets citus prune shards instead of scanning
  // every one.
  static executedContractResultsQuery = `select ${ContractResult.CONSENSUS_TIMESTAMP}
        from ${ContractResult.tableName}
        where ${ContractResult.CONSENSUS_TIMESTAMP} = any($1)
          and ${ContractResult.CONTRACT_ID} = any($2)
          and ${ContractResult.GAS_CONSUMED} > 0
        order by ${ContractResult.CONSENSUS_TIMESTAMP} desc
        limit 1`;

  getContractResultsByIdAndFiltersQuery(whereConditions, whereParams, order, limit) {
    const params = whereParams;
    const query = [
      ContractService.contractResultsWithEvmAddressQuery,
      ContractService.joinContractResultWithEvmAddress,
      whereConditions.length > 0 ? `where ${whereConditions.join(' and ')}` : '',
      super.getOrderByQuery(OrderSpec.from(ContractResult.getFullName(ContractResult.CONSENSUS_TIMESTAMP), order)),
      super.getLimitQuery(whereParams.length + 1),
    ].join('\n');
    params.push(limit);
    return [query, params];
  }

  getSyntheticContractResultsQuery(whereConditions, whereParams, order, limit, excludeWildcard = true) {
    const params = [...whereParams];
    const contractResultAlias = `${ContractResult.tableAlias}.`;
    const clAlias = `${ContractLog.tableAlias}.`;

    const logContractIdExpression = `coalesce(${clAlias}${ContractLog.ROOT_CONTRACT_ID}, ${clAlias}${ContractLog.CONTRACT_ID})`;

    const allConditions = whereConditions
      .filter((condition) => {
        // synthetic logs have no nonce or sender_id; callers filtering on those use includeSynthetic=false
        if (condition.includes(ContractResult.TRANSACTION_NONCE)) {
          return false;
        }
        if (
          condition.includes(ContractResult.SENDER_ID) ||
          condition.includes(`${contractResultAlias}${ContractResult.TRANSACTION_RESULT}`)
        ) {
          return false;
        }
        return true;
      })
      .map((condition) => {
        if (condition.includes(`${contractResultAlias}${ContractResult.CONSENSUS_TIMESTAMP}`)) {
          return condition.replaceAll(
            `${contractResultAlias}${ContractResult.CONSENSUS_TIMESTAMP}`,
            `${clAlias}${ContractLog.CONSENSUS_TIMESTAMP}`
          );
        }
        if (condition.includes(`${contractResultAlias}${ContractResult.TRANSACTION_INDEX}`)) {
          return condition.replaceAll(
            `${contractResultAlias}${ContractResult.TRANSACTION_INDEX}`,
            `${clAlias}${ContractLog.TRANSACTION_INDEX}`
          );
        }
        if (condition.includes(`${contractResultAlias}${ContractResult.CONTRACT_ID}`)) {
          return condition.replaceAll(`${contractResultAlias}${ContractResult.CONTRACT_ID}`, logContractIdExpression);
        }
        return condition;
      });

    allConditions.push(`${clAlias}${ContractLog.SYNTHETIC} is true`);
    if (excludeWildcard) {
      allConditions.push(`(${this.syntheticNftWildcardTransferPredicate(params)})`);
    }

    const whereClause = `where ${allConditions.join(' and ')}`;
    params.push(limit);
    const limitParam = params.length;

    const query = `
      with synth_raw as (
        select distinct on (${clAlias}${ContractLog.CONSENSUS_TIMESTAMP})
          ${clAlias}${ContractLog.CONSENSUS_TIMESTAMP},
          coalesce(${clAlias}${ContractLog.ROOT_CONTRACT_ID}, ${clAlias}${ContractLog.CONTRACT_ID}) as ${
      ContractResult.CONTRACT_ID
    },
          ${clAlias}${ContractLog.TRANSACTION_HASH},
          ${clAlias}${ContractLog.TRANSACTION_INDEX},
          ${clAlias}${ContractLog.PAYER_ACCOUNT_ID}
        from ${ContractLog.tableName} ${ContractLog.tableAlias}
        ${whereClause}
        order by ${clAlias}${ContractLog.CONSENSUS_TIMESTAMP} ${order}, ${clAlias}${ContractLog.INDEX} ${order}
        limit $${limitParam}
      ), contract_evm_address as (
        select ${Entity.getFullName(Entity.ID)}, ${Entity.getFullName(Entity.EVM_ADDRESS)}
        from synth_raw
        join ${Entity.tableName} ${Entity.tableAlias} on synth_raw.${ContractResult.CONTRACT_ID} = ${Entity.getFullName(
      Entity.ID
    )}
        group by synth_raw.${ContractResult.CONTRACT_ID}, ${Entity.getFullName(Entity.ID)}
      )
      select
        null::bigint as ${ContractResult.AMOUNT},
        null::bytea as ${ContractResult.BLOOM},
        null::bytea as ${ContractResult.CALL_RESULT},
        false as ${ContractResult.CHILD},
        synth_raw.${ContractResult.CONSENSUS_TIMESTAMP},
        synth_raw.${ContractResult.CONTRACT_ID},
        null::bigint[] as ${ContractResult.CREATED_CONTRACT_IDS},
        null::text as ${ContractResult.ERROR_MESSAGE},
        null::bytea as ${ContractResult.FAILED_INITCODE},
        '\\x'::bytea as ${ContractResult.FUNCTION_PARAMETERS},
        null::bytea as ${ContractResult.FUNCTION_RESULT},
        null::bigint as ${ContractResult.GAS_CONSUMED},
        0::bigint as ${ContractResult.GAS_LIMIT},
        null::bigint as ${ContractResult.GAS_USED},
        synth_raw.${ContractResult.PAYER_ACCOUNT_ID},
        synth_raw.${ContractResult.PAYER_ACCOUNT_ID} as ${ContractResult.SENDER_ID},
        synth_raw.${ContractResult.TRANSACTION_HASH},
        synth_raw.${ContractResult.TRANSACTION_INDEX},
        0::integer as ${ContractResult.TRANSACTION_NONCE},
        ${successTransactionResult}::smallint as ${ContractResult.TRANSACTION_RESULT},
        coalesce((select ${Entity.EVM_ADDRESS} from contract_evm_address where ${Entity.ID} = synth_raw.${
      ContractResult.CONTRACT_ID
    }), '') as ${Entity.EVM_ADDRESS}
      from synth_raw
      order by synth_raw.${ContractResult.CONSENSUS_TIMESTAMP} ${order}
    `;

    return [query, params];
  }

  async getContractResultsByIdAndFilters(
    whereConditions = [],
    whereParams = [],
    order = orderFilterValues.DESC,
    limit = defaultLimit,
    includeSynthetic = false
  ) {
    const originalWhereParams = [...whereParams];
    const [query, params] = this.getContractResultsByIdAndFiltersQuery(whereConditions, whereParams, order, limit);

    if (!includeSynthetic) {
      const rows = await super.getRows(query, params);
      return rows.map((cr) => ({...new ContractResult(cr), hash: cr.hash}));
    }

    const [syntheticQuery, syntheticParams] = this.getSyntheticContractResultsQuery(
      whereConditions,
      originalWhereParams,
      order,
      limit
    );
    const [rows, syntheticRows] = await Promise.all([
      super.getRows(query, params),
      super.getRows(syntheticQuery, syntheticParams),
    ]);

    const isDesc = order === orderFilterValues.DESC;
    const defaultValue = isDesc ? MIN_LONG : MAX_LONG;
    const knownTimestamps = new Set(rows.map((row) => row[ContractResult.CONSENSUS_TIMESTAMP]));
    const merged = [];
    let i = 0;
    let j = 0;
    while (merged.length < limit && (i < rows.length || j < syntheticRows.length)) {
      if (j < syntheticRows.length && knownTimestamps.has(syntheticRows[j][ContractResult.CONSENSUS_TIMESTAMP])) {
        j++;
        continue;
      }

      const aTs = i < rows.length ? BigInt(rows[i][ContractResult.CONSENSUS_TIMESTAMP]) : defaultValue;
      const bTs =
        j < syntheticRows.length ? BigInt(syntheticRows[j][ContractResult.CONSENSUS_TIMESTAMP]) : defaultValue;
      const pickA = isDesc ? aTs >= bTs : aTs <= bTs;
      const cr = pickA ? rows[i++] : syntheticRows[j++];
      merged.push({...new ContractResult(cr), hash: cr.hash});
    }

    return merged;
  }

  async getContractStateByIdAndFilters(
    whereConditions = [],
    order = orderFilterValues.ASC,
    limit = defaultLimit,
    timestamp = false
  ) {
    let orderClause = this.getOrderByQuery(OrderSpec.from(ContractStateChange.SLOT, order));
    const {where, params} = this.buildWhereSqlStatement(whereConditions);
    const limitClause = this.getLimitQuery(params.push(limit));
    let query = [ContractService.contractStateQuery, where, orderClause, limitClause].join(' ');

    if (timestamp) {
      //timestamp order needs to be always desc to get only the latest changes until the provided timestamp
      orderClause = this.getOrderByQuery(
        OrderSpec.from(ContractStateChange.SLOT, order),
        OrderSpec.from(ContractStateChange.CONSENSUS_TIMESTAMP, orderFilterValues.DESC)
      );

      // A nested EVM execution's state changes are superseded by its enclosing execution's at an earlier timestamp
      const notNested = `and ${ContractStateChange.getFullName(ContractStateChange.NESTED)} is false`;
      query = [ContractService.contractStateTimestampQuery, where, notNested, orderClause, limitClause].join(' ');
    }
    const rows = await super.getRows(query, params);
    return rows.map((row) => new ContractState(row));
  }

  async getContractResultsByTimestamps(timestamps, involvedContractIds = [], includeSynthetic = false) {
    let params = [timestamps];
    let timestampsOpAndValue = '= $1';
    if (Array.isArray(timestamps)) {
      params = timestamps;
      const positions = range(1, timestamps.length + 1).map((i) => `$${i}`);
      timestampsOpAndValue = `in (${positions})`;
    }
    const conditions = [`${ContractResult.getFullName(ContractResult.CONSENSUS_TIMESTAMP)} ${timestampsOpAndValue}`];
    if (involvedContractIds.length) {
      conditions.push(
        `${ContractResult.getFullName(ContractResult.CONTRACT_ID)} in (${involvedContractIds.join(',')})`
      );
    }
    const whereClause = ` where ${conditions.join(' and ')} `;
    const query = [
      `with ${ContractService.entityCTE} `,
      ContractService.contractResultsWithEvmAddressQuery,
      ContractService.joinContractResultWithEvmAddress,
      whereClause,
    ].join('\n');

    const rows = await super.getRows(query, params);
    if (rows.length !== 0 || !includeSynthetic) {
      return rows.map((row) => {
        return {
          ...new ContractResult(row),
          evmAddress: row.evm_address,
        };
      });
    }

    // Fall back to a synthetic result built from contract_log.
    const [syntheticQuery, syntheticParams] = this.getSyntheticContractResultsQuery(
      conditions,
      params,
      'asc',
      1,
      false
    );
    const syntheticRows = await super.getRows(syntheticQuery, syntheticParams);
    return syntheticRows.map((row) => {
      return {
        ...new ContractResult(row),
        evmAddress: row.evm_address,
      };
    });
  }

  /**
   * Retrieves contract transaction details based on the eth hash
   *
   * @param {Buffer} hash eth transaction hash or 32-byte hedera transaction hash prefix
   * @return {Promise<{ContractTransactionHash}[]>}
   */
  async getContractTransactionDetailsByHash(hash) {
    const rows = await super.getRows(ContractService.ethereumTransactionsByHashQuery, [hash]);
    if (rows.length !== 0) {
      const preferred = await this.pickPreferredContractTransactionHash(rows);
      return [new ContractTransactionHash(preferred)];
    }

    if (!config.query.syntheticContractResults) {
      return [];
    }

    // Resolve hash -> timestamp via the indexed transaction_hash table, then query contract_log by timestamp.
    const transactionHashRows = await getTransactionHash(hash, {order: 'asc'});
    if (transactionHashRows.length === 0) {
      return [];
    }
    const {consensus_timestamp: consensusTimestamp} = transactionHashRows[0];

    const clAlias = `${ContractLog.tableAlias}.`;
    const params = [consensusTimestamp];
    const conditions = [
      `${clAlias}${ContractLog.CONSENSUS_TIMESTAMP} = $1`,
      `${clAlias}${ContractLog.SYNTHETIC} is true`,
    ];

    const query = `
      select
        ${clAlias}${ContractLog.PAYER_ACCOUNT_ID} as ${ContractTransactionHash.PAYER_ACCOUNT_ID},
        coalesce(${clAlias}${ContractLog.ROOT_CONTRACT_ID}, ${clAlias}${ContractLog.CONTRACT_ID}) as ${
      ContractTransactionHash.ENTITY_ID
    },
        ${clAlias}${ContractLog.TRANSACTION_HASH} as ${ContractTransactionHash.HASH},
        ${clAlias}${ContractLog.CONSENSUS_TIMESTAMP} as ${ContractTransactionHash.CONSENSUS_TIMESTAMP},
        ${successTransactionResult} as ${ContractTransactionHash.TRANSACTION_RESULT}
      from ${ContractLog.tableName} ${ContractLog.tableAlias}
      where ${conditions.join(' and ')}
      order by ${clAlias}${ContractLog.CONSENSUS_TIMESTAMP}, ${clAlias}${ContractLog.INDEX}
      limit 1
    `;
    const syntheticRows = await super.getRows(query, params);
    return syntheticRows.map((row) => new ContractTransactionHash(row));
  }

  /**
   * Selects the row that best represents a transaction hash shared by multiple results. A successful result always
   * wins (the query sorts it first). Otherwise the genuine execution is preferred over a pre-execution failure result
   * sharing the hash by checking which candidates consumed gas (positive gas_consumed), falling back to the latest by
   * consensus timestamp (the input order).
   */
  async pickPreferredContractTransactionHash(rows) {
    if (
      rows.length === 1 ||
      Number(rows[0][ContractTransactionHash.TRANSACTION_RESULT]) === Number(successTransactionResult)
    ) {
      return rows[0];
    }

    const timestamps = rows.map((row) => row[ContractTransactionHash.CONSENSUS_TIMESTAMP]);
    const contractIds = rows.map((row) => row[ContractTransactionHash.ENTITY_ID]);
    const executed = await super.getRows(ContractService.executedContractResultsQuery, [timestamps, contractIds]);
    if (executed.length === 0) {
      return rows[0];
    }

    const executedTimestamp = executed[0][ContractResult.CONSENSUS_TIMESTAMP];
    return rows.find((row) => row[ContractTransactionHash.CONSENSUS_TIMESTAMP] === executedTimestamp) ?? rows[0];
  }

  async getInvolvedContractsByTimestampAndContractId(timestamp, contractId, matchByPayerAccount = false) {
    if (!timestamp || contractId === null || contractId === undefined) {
      return null;
    }
    const contractDetails = await super.getSingleRow(ContractService.involvedContractsQuery, [timestamp, contractId]);
    if (contractDetails !== null) {
      return new ContractTransaction(contractDetails);
    }

    if (!config.query.syntheticContractResults) {
      return null;
    }

    // Fall back to contract_log, matched by contract entity or payer per caller intent.
    const clAlias = `${ContractLog.tableAlias}.`;
    const params = [timestamp, contractId];
    const matchCondition = matchByPayerAccount
      ? `${clAlias}${ContractLog.PAYER_ACCOUNT_ID} = $2`
      : `coalesce(${clAlias}${ContractLog.ROOT_CONTRACT_ID}, ${clAlias}${ContractLog.CONTRACT_ID}) = $2`;
    const conditions = [
      `${clAlias}${ContractLog.CONSENSUS_TIMESTAMP} = $1`,
      `${clAlias}${ContractLog.SYNTHETIC} is true`,
      matchCondition,
    ];

    const query = `
      with matched as (
        select
          ${clAlias}${ContractLog.PAYER_ACCOUNT_ID} as ${ContractTransaction.PAYER_ACCOUNT_ID},
          coalesce(${clAlias}${ContractLog.ROOT_CONTRACT_ID}, ${clAlias}${ContractLog.CONTRACT_ID}) as ${
      ContractTransaction.ENTITY_ID
    },
          ${clAlias}${ContractLog.CONSENSUS_TIMESTAMP} as ${ContractTransaction.CONSENSUS_TIMESTAMP}
        from ${ContractLog.tableName} ${ContractLog.tableAlias}
        where ${conditions.join(' and ')}
        order by ${clAlias}${ContractLog.CONSENSUS_TIMESTAMP}, ${clAlias}${ContractLog.INDEX}
        limit 1
      ), involved_contracts as (
        select array_agg(distinct coalesce(${clAlias}${ContractLog.ROOT_CONTRACT_ID}, ${clAlias}${
      ContractLog.CONTRACT_ID
    })) as ${ContractTransaction.CONTRACT_IDS}
        from ${ContractLog.tableName} ${ContractLog.tableAlias}
        where ${clAlias}${ContractLog.CONSENSUS_TIMESTAMP} = $1 and ${clAlias}${ContractLog.SYNTHETIC} is true
      )
      select matched.*, involved_contracts.${ContractTransaction.CONTRACT_IDS}
      from matched, involved_contracts
    `;
    const syntheticDetails = await super.getSingleRow(query, params);
    return syntheticDetails === null ? null : new ContractTransaction(syntheticDetails);
  }

  /**
   * "Keep" predicate matching every log except an NFT wildcard-transfer log (topic0 = Transfer AND
   * topic3 = 0xffffffffffffffff), regardless of whether it is stream-ingested or importer-generated synthetic. NULL
   * topic0 or topic3 is kept via IS DISTINCT FROM. Pushes the two topic params and returns the predicate without any
   * synthetic guard, so callers can compose their own synthetic handling (see appendSyntheticNftTransferExclusion).
   *
   * @param {*[]} params
   * @return {string}
   */
  syntheticNftWildcardTransferPredicate(params) {
    params.push(TRANSFER_EVENT_TOPIC0, SYNTHETIC_NFT_SERIAL_TOPIC3);
    return `${ContractLog.getFullName(ContractLog.TOPIC0)} is distinct from $${
      params.length - 1
    } or ${ContractLog.getFullName(ContractLog.TOPIC3)} is distinct from $${params.length}`;
  }

  /**
   * Exclude importer-generated synthetic NFT treasury-change Transfer logs (synthetic = true AND topic0 = Transfer AND
   * topic3 = 0xffffffffffffffff) from queries that return a mix of synthetic and genuine logs. The synthetic flag is the
   * authoritative discriminator; without it genuine EVM logs whose indexed tokenId is 2^64-1 (stored as the same trimmed
   * topic3) would be wrongly suppressed. Non-synthetic logs are kept via IS NOT TRUE.
   *
   * @param {*[]} params
   * @param {string[]} conditions
   */
  appendSyntheticNftTransferExclusion(params, conditions) {
    conditions.push(
      `(${ContractLog.getFullName(ContractLog.SYNTHETIC)} is not true or ${this.syntheticNftWildcardTransferPredicate(
        params
      )})`
    );
  }

  /**
   * Build sql query for retrieving contract logs
   * @param query
   * @returns {[string, *[]]}
   */
  getContractLogsQuery({lower, inner, upper, params, conditions, order, limit}) {
    this.appendSyntheticNftTransferExclusion(params, conditions);

    params.push(limit);
    const orderClause = super.getOrderByQuery(
      OrderSpec.from(ContractLog.getFullName(ContractLog.CONSENSUS_TIMESTAMP), order),
      OrderSpec.from(ContractLog.getFullName(ContractLog.INDEX), order)
    );
    const orderClauseNoAlias = super.getOrderByQuery(
      OrderSpec.from(ContractLog.CONSENSUS_TIMESTAMP, order),
      OrderSpec.from(ContractLog.INDEX, order)
    );
    const limitClause = super.getLimitQuery(params.length);

    const subQueries = [lower, inner, upper]
      .filter((filters) => filters.length !== 0)
      .map((filters) =>
        super.buildSelectQuery(
          ContractService.contractLogsExtendedQuery,
          params,
          conditions,
          orderClause,
          limitClause,
          filters.map((filter) => ({
            ...filter,
            column: ContractLog.getFullName(ContractService.contractLogsPaginationColumns[filter.key]),
          }))
        )
      );

    let sqlQuery;
    if (subQueries.length === 0) {
      // if all three filters are empty, the subqueries will be empty too, just create the query with empty filters
      sqlQuery = super.buildSelectQuery(
        ContractService.contractLogsExtendedQuery,
        params,
        conditions,
        orderClause,
        limitClause
      );
    } else if (subQueries.length === 1) {
      sqlQuery = subQueries[0];
    } else {
      sqlQuery = [subQueries.map((q) => `(${q})`).join('\nunion\n'), orderClauseNoAlias, limitClause].join('\n');
    }

    return [sqlQuery, params];
  }

  /**
   * Retrieves contract logs based on contract id and various filters
   *
   * @param query
   * @returns {Promise<ContractLog[]>} the result of the getContractLogs query
   */
  async getContractLogs(query) {
    const [sqlQuery, params] = this.getContractLogsQuery(query);
    const rows = await super.getRows(sqlQuery, params);
    if (rows.length === 0) {
      return rows;
    }

    const timestamps = [];
    // The timestamps are ordered, and may have duplicates, dedup them
    rows.forEach((row) => {
      if (row.consensus_timestamp !== timestamps[timestamps.length - 1]) {
        timestamps.push(row.consensus_timestamp);
      }
    });
    const recordFileMap = await RecordFileService.getRecordFileBlockDetailsFromTimestampArray(timestamps);

    return rows.map((cr) => new ContractLog(cr, recordFileMap.get(cr.consensus_timestamp)));
  }

  async getContractLogsByTimestamps(timestamps, involvedContractIds = []) {
    let params = [timestamps];
    let timestampsOpAndValue = '= $1';
    if (Array.isArray(timestamps)) {
      params = timestamps;
      const positions = range(1, timestamps.length + 1).map((i) => `$${i}`);
      timestampsOpAndValue = `in (${positions})`;
    }

    const conditions = [`${ContractLog.CONSENSUS_TIMESTAMP} ${timestampsOpAndValue}`];
    if (involvedContractIds.length) {
      conditions.push(`${ContractLog.CONTRACT_ID} in (${involvedContractIds.join(',')})`);
    }

    this.appendSyntheticNftTransferExclusion(params, conditions);

    const whereClause = `where ${conditions.join(' and ')}`;
    const orderClause = `order by ${ContractLog.CONSENSUS_TIMESTAMP}, ${ContractLog.INDEX}`;

    const query = [ContractService.contractLogsWithEvmAddressQuery, whereClause, orderClause].join('\n');
    const rows = await super.getRows(query, params);
    return rows.map((row) => new ContractLog(row));
  }

  async getContractStateChangesByTimestamps(timestamps, contractId = null, involvedContractIds = []) {
    let params = [timestamps];
    let timestampsOpAndValue = '= $1';
    if (Array.isArray(timestamps)) {
      params = timestamps;
      const positions = range(1, timestamps.length + 1).map((i) => `$${i}`);
      timestampsOpAndValue = `in (${positions})`;
    }

    const conditions = [`${ContractStateChange.CONSENSUS_TIMESTAMP} ${timestampsOpAndValue}`];
    const contractIdsQuery = involvedContractIds?.length
      ? `${ContractStateChange.CONTRACT_ID} in (${involvedContractIds.join(',')})`
      : true;
    if (contractId) {
      params.push(contractId);
      conditions.push(
        `(${ContractStateChange.CONTRACT_ID} = $${params.length} or (${contractIdsQuery} and migration is false))`
      );
    } else {
      conditions.push(contractIdsQuery);
      conditions.push(`${ContractStateChange.MIGRATION} is false`);
    }

    const whereClause = 'where ' + conditions.join(' and ');
    const orderClause = `order by ${ContractStateChange.CONSENSUS_TIMESTAMP}, ${ContractStateChange.CONTRACT_ID}, ${ContractStateChange.SLOT}`;
    const query = [ContractService.contractStateChangesQuery, whereClause, orderClause].join('\n');
    const rows = await super.getRows(query, params);

    return rows.map((row) => {
      return {
        ...new ContractStateChange(row),
        evmAddress: row.evm_address,
      };
    });
  }

  async getContractIdByEvmAddress(evmAddressFilter) {
    const create2EvmAddress = evmAddressFilter.create2_evm_address;
    const rows = await super.getRows(ContractService.contractIdByEvmAddressQuery, [
      Buffer.from(create2EvmAddress, 'hex'),
    ]);
    if (rows.length === 0) {
      return null;
    }
    // since evm_address is not a unique index, it is important to make this check.
    if (rows.length > 1) {
      throw new Error(`More than one contract or account with the evm address 0x${create2EvmAddress} have been found.`);
    }

    return rows[0].id;
  }

  async computeContractIdFromString(contractIdValue) {
    const contractIdParts = EntityId.computeContractIdPartsFromContractIdValue(contractIdValue);

    if (contractIdParts.create2_evm_address) {
      return this.getContractIdByEvmAddress(contractIdParts);
    }

    return EntityId.parseString(contractIdValue, {paramName: filterKeys.CONTRACTID}).getEncodedId();
  }

  async getContractActionsByConsensusTimestamp(consensusTimestamp, payerAccountId, filters, order, limit) {
    const params = [consensusTimestamp, payerAccountId];
    return this.getContractActions(
      ContractService.contractActionsByConsensusTimestampQuery,
      params,
      filters,
      order,
      limit
    );
  }

  async getContractActions(baseQuery, params, filters, order, limit) {
    let whereClause = ``;
    if (filters && filters.length) {
      for (const filter of filters) {
        if (filter.key === 'index') {
          params.push(filter.value);
          whereClause += `\nand ${ContractAction.INDEX}${filter.operator}$${params.length}`;
        }
      }
    }

    const orderClause = super.getOrderByQuery(OrderSpec.from(ContractAction.INDEX, order));

    params.push(limit);
    const limitClause = super.getLimitQuery(params.length);

    const query = [baseQuery, whereClause, orderClause, limitClause].join('\n');

    const rows = await super.getRows(query, params);
    return rows.map((row) => new ContractAction(row));
  }

  /**
   * Get the ethereum transaction matching the payer and timestamp pairs. Note the payers array and timestamps array
   * should have equal length
   *
   * @param payers
   * @param timestamps
   * @returns {Promise<{Map}>}
   */
  async getEthereumTransactionsByPayerAndTimestampArray(payers, timestamps) {
    const transactionMap = new Map();
    if (isEmpty(payers) || isEmpty(timestamps)) {
      return transactionMap;
    }

    let maxTimestamp = -1n;
    let minTimestamp = MAX_LONG;
    timestamps.forEach((timestamp) => {
      if (timestamp > maxTimestamp) {
        maxTimestamp = timestamp;
      }
      if (timestamp < minTimestamp) {
        minTimestamp = timestamp;
      }
    });

    const rows = await super.getRows(ContractService.ethereumTransactionByPayerAndTimestampArrayQuery, [
      payers,
      timestamps,
      minTimestamp,
      maxTimestamp,
    ]);

    rows.forEach((row) => transactionMap.set(row.consensus_timestamp, new EthereumTransaction(row)));

    return transactionMap;
  }
}

export default new ContractService();
