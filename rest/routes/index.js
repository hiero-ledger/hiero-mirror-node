// SPDX-License-Identifier: Apache-2.0

import {apiPrefix, requestPathLabel} from '../constants';

import AccountRoutes from './accountRoute';
import BlockRoutes from './blockRoute';
import ContractRoutes from './contractRoute';

/**
 * Records the complete registered request path as res.locals[requestPathLabel]
 *
 * @param req
 * @param res
 */
const recordRequestPath = (req, res) => {
  const path = req.route?.path;
  if (path && !path.startsWith(apiPrefix) && !res.locals[requestPathLabel]) {
    res.locals[requestPathLabel] = `${req.baseUrl}${req.route.path}`.replace(/\/+$/g, '');
  }
};

/**
 * Registers router level middlewares to record the request path for both successful and failed requests.
 *
 * @param router
 */
const registerRequestPathRecorder = (router) => {
  router.useExt(async (req, res) => recordRequestPath(req, res));
  // req.baseUrl is reset to the parent's once the error leaves the router, so the path has to be recorded here.
  // Not useExt, which would call next() without the error.
  router.use((err, req, res, next) => {
    recordRequestPath(req, res);
    next(err);
  });
};

[AccountRoutes, BlockRoutes, ContractRoutes].forEach(({router}) => registerRequestPathRecorder(router));

export {AccountRoutes, BlockRoutes, ContractRoutes};
