// SPDX-License-Identifier: Apache-2.0

import http from 'k6/http';

import {MultiIdScenarioBuilder} from '../../../lib/common.js';
import {isValidPrestateResponse} from '../common.js';
import {SharedArray} from 'k6/data';

const baseUrl = __ENV.BASE_URL_PREFIX;
const transactionIds = new SharedArray('target IDs', function () {
  const envString = __ENV.TRANSACTION_IDS || '';
  return envString
    .split(',')
    .map((s) => s.trim())
    .filter((s) => s.length > 0);
});

const params = {
  headers: {
    'Accept-Encoding': 'gzip',
  },
};

const {options, run} = new MultiIdScenarioBuilder(transactionIds, 'WEB3')
  .name('prestateAllEnabled')
  .url(`${baseUrl}/contracts/results/{id}/prestate?diff=true&code=true&storage=true`)
  .request((url) => http.get(url, params))
  // In diff mode unchanged accounts are omitted, but an executed transaction always charges its sender.
  .check('Prestate response is valid.', (r) => isValidPrestateResponse(r, (pre) => pre.length > 0))
  .build();

export {options, run};
