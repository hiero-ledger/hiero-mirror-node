// SPDX-License-Identifier: Apache-2.0

import {check} from 'k6';
import {getOptionsWithScenario, recordRequestDuration} from '../../../lib/common.js';
import {isNonErrorResponse, jsonPost} from '../common.js';

const contract = __ENV.DEFAULT_CONTRACT_ADDRESS;
const testName = 'simulateAllDisabled';
const url = `${__ENV.BASE_URL_PREFIX}/contracts/simulate`;

// A single call to multiplySimpleNumbers() without overrides and transfer tracing
const payload = JSON.stringify({
  block_state_calls: [
    {
      calls: [{data: '0x8070450f', to: contract}],
    },
  ],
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
