// SPDX-License-Identifier: Apache-2.0

import {check} from 'k6';
import {getOptionsWithScenario, recordRequestDuration} from '../../../lib/common.js';
import {isNonErrorResponse, jsonPost} from '../common.js';

const contract = __ENV.DEFAULT_CONTRACT_ADDRESS;
const payer = __ENV.PAYER_ACCOUNT;
const testName = 'simulateAllEnabled';
const url = `${__ENV.BASE_URL_PREFIX}/contracts/simulate`;

// Balances in tinybars
const CONTRACT_BALANCE = 10_000_000_000;
const PAYER_BALANCE = 100_000_000_000_000;

const toUint256 = (value) => value.toString(16).padStart(64, '0');

// Without number and time, each block is the one after the previous block.
const BLOCK_OVERRIDE = {
  base_fee_per_gas: 0,
  fee_recipient: payer,
  gas_limit: 15_000_000,
  prev_randao: 1,
};

// Two blocks with the maximum number of calls each, with block and state overrides and transfer tracing. In each
// block the first call creates a child contract and funds it, and the second one reads the child's balance from the
// state the first call left. The second block runs on the state the first block left.
const payload = JSON.stringify({
  block_state_calls: [
    {
      block_override: BLOCK_OVERRIDE,
      calls: [
        {data: '0x0419eca5' + toUint256(100), from: payer, to: contract}, // createChild(100)
        {data: '0x6896fabf', from: payer, to: contract}, // getAccountBalance()
      ],
      state_overrides: [
        {address: contract, balance: CONTRACT_BALANCE},
        {address: payer, balance: PAYER_BALANCE},
      ],
    },
    {
      block_override: BLOCK_OVERRIDE,
      calls: [
        {data: '0x0419eca5' + toUint256(200), from: payer, to: contract}, // createChild(200)
        {data: '0x6896fabf', from: payer, to: contract}, // getAccountBalance()
      ],
    },
  ],
  trace_transfers: true,
});

const options = getOptionsWithScenario(testName, null, {suite: 'WEB3', url: '/contracts/simulate'});

const run = function () {
  const response = jsonPost(url, payload);
  const passed = check(response, {
    [testName]: (r) => isNonErrorResponse(r) && r.json('result').every((result) => result.success),
  });
  recordRequestDuration(response, passed);
};

export {options, run};
