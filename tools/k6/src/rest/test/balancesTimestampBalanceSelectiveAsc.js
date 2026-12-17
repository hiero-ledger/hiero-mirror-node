// SPDX-License-Identifier: Apache-2.0

import http from 'k6/http';

import {isValidListResponse, RestTestScenarioBuilder} from '../libex/common.js';
import {balanceListName} from '../libex/constants.js';

const urlTag = '/balances?timestamp=X&account.balance=gte:X&order=asc&limit=X';

const getUrl = (testParameters) =>
  `/balances?timestamp=${testParameters['DEFAULT_BALANCE_TIMESTAMP']}&account.balance=gte:${testParameters['DEFAULT_BALANCE_FILTER_SELECTIVE']}&order=asc&limit=${testParameters['DEFAULT_LIMIT']}`;

const {options, run, setup} = new RestTestScenarioBuilder()
  .name('balancesTimestampBalanceSelectiveAsc') // use unique scenario name among all tests
  .tags({url: urlTag})
  .request((testParameters) => {
    const url = `${testParameters['BASE_URL_PREFIX']}${getUrl(testParameters)}`;
    return http.get(url);
  })
  .check('Balances with timestamp and selective ascending balance filter OK', (r) =>
    isValidListResponse(r, balanceListName)
  )
  .build();

export {getUrl, options, run, setup};
