// SPDX-License-Identifier: Apache-2.0

import {EventEmitter} from 'events';
import express from 'express';
import request from 'supertest';

import {apiPrefix} from '../../constants';
import {handleError} from '../../middleware';
import {metricsHandler} from '../../middleware/metricsHandler';
import {AccountRoutes, BlockRoutes, ContractRoutes} from '../../routes';

const createResponse = () => {
  const res = new EventEmitter();
  res.statusCode = 200;
  res.locals = {};
  res.writableFinished = false;
  res.write = () => true;
  res.end = () => {
    res.writableFinished = true;
    res.emit('finish');
    res.emit('close');
    return res;
  };
  res.set = () => res;
  res.status = () => res;
  res.send = () => res;
  return res;
};

const createRequest = (overrides = {}) => ({
  url: '/api/v1/transactions',
  method: 'GET',
  headers: {},
  baseUrl: '/api/v1',
  route: {path: '/transactions'},
  ...overrides,
});

// Mounts the sub-routers and the error handler the same way server.js does
const createApp = () => {
  const app = express();
  app.use(metricsHandler());
  for (const {resource, router} of [AccountRoutes, BlockRoutes, ContractRoutes]) {
    app.use(`${apiPrefix}/${resource}`, router);
  }
  app.use(handleError);
  return app;
};

const scrape = async (middleware) => {
  let body = '';
  const res = {
    set: () => res,
    status: () => res,
    send: (payload) => {
      body = payload;
      return res;
    },
  };
  await middleware({url: '/swagger/metrics/', method: 'GET', headers: {}}, res, () => {});
  return body;
};

describe('metricsHandler', () => {
  test('records a client close when the response never finishes', async () => {
    const middleware = metricsHandler();
    const res = createResponse();
    middleware(createRequest(), res, () => {});

    res.emit('close');

    const body = await scrape(middleware);
    expect(body).toContain('code="499"');
    expect(body).toMatch(/api_request_duration_milliseconds.*code="499"/);
    expect(body).not.toContain('code="200"');
  });

  test('records a finished response once when close follows finish', async () => {
    const middleware = metricsHandler();
    const res = createResponse();
    middleware(createRequest(), res, () => {});

    res.statusCode = 200;
    res.end();

    const body = await scrape(middleware);
    expect(body).toContain('code="200"');
    expect(body).not.toContain('code="499"');
  });

  test('records the mount path of a sub-router route on 499', async () => {
    const middleware = metricsHandler();
    const res = createResponse();
    middleware(createRequest({url: '/api/v1/blocks', baseUrl: '/api/v1/blocks', route: {path: '/'}}), res, () => {});

    res.emit('close');

    const body = await scrape(middleware);
    expect(body).toContain('path="/api/v1/blocks",code="499"');
  });

  // Requests fail validation before any database access
  test.each`
    url                                              | path
    ${'/api/v1/accounts/invalid/nfts'}               | ${'/api/v1/accounts/{idOrAliasOrEvmAddress}/nfts'}
    ${'/api/v1/blocks?limit=invalid'}                | ${'/api/v1/blocks'}
    ${'/api/v1/blocks/invalid'}                      | ${'/api/v1/blocks/{hashOrNumber}'}
    ${'/api/v1/contracts/invalid/results/logs'}      | ${'/api/v1/contracts/{contractId}/results/logs'}
    ${'/api/v1/contracts/results?timestamp=invalid'} | ${'/api/v1/contracts/results'}
  `('records path $path for failed request $url', async ({url, path}) => {
    const app = createApp();
    await request(app).get(url).expect(400);

    const {text} = await request(app).get('/swagger/metrics/').expect(200);
    expect(text).toContain(`method="GET",path="${path}",code="400"`);
    expect(text).not.toMatch(/path="[^"]*\/\//);
  });
});
