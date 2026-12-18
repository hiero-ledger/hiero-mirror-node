// SPDX-License-Identifier: Apache-2.0

import {getSequentialTestScenarios} from '../../lib/common.js';
import http from 'k6/http';

// import test modules
import * as contractCallAllowance from './contractCallAllowance.js';
import * as contractCallApproved from './contractCallApproved.js';
import * as contractCallApprovedForAll from './contractCallApprovedForAll.js';
import * as contractCallBalance from './contractCallBalance.js';
import * as contractCallBalanceOf from './contractCallBalanceOf.js';
import * as contractCallDecimals from './contractCallDecimals.js';
import * as contractCallFungibleTokenInfo from './contractCallFungibleTokenInfo.js';
import * as contractCallIdentifier from './contractCallIdentifier.js';
import * as contractCallIsFrozen from './contractCallIsFrozen.js';
import * as contractCallIsKyc from './contractCallIsKyc.js';
import * as contractCallIsToken from './contractCallIsToken.js';
import * as contractCallMultiply from './contractCallMultiply.js';
import * as contractCallName from './contractCallName.js';
import * as contractCallNonFungibleTokenInfo from './contractCallNonFungibleTokenInfo.js';
import * as contractCallOwnerOf from './contractCallOwnerOf.js';
import * as contractCallReceive from './contractCallReceive.js';
import * as contractCallSender from './contractCallSender.js';
import * as contractCallSymbol from './contractCallSymbol.js';
import * as contractCallTokenCustomFees from './contractCallTokenCustomFees.js';
import * as contractCallTokenDefaultFreezeStatus from './contractCallTokenDefaultFreezeStatus.js';
import * as contractCallTokenDefaultKycStatus from './contractCallTokenDefaultKycStatus.js';
import * as contractCallTokenExpiryInfo from './contractCallTokenExpiryInfo.js';
import * as contractCallTokenInfo from './contractCallTokenInfo.js';
import * as contractCallTokenKey from './contractCallTokenKey.js';
import * as contractCallTokenType from './contractCallTokenType.js';
import * as contractCallTokenURI from './contractCallTokenURI.js';
import * as contractCallTotalSupply from './contractCallTotalSupply.js';
import * as contractCallEstimateFungibleTokenCustomFees from './contractCallEstimateFungibleTokenCustomFees.js';
import * as contractCallEstimateNftCustomFees from './contractCallEstimateNftCustomFees.js';
import * as contractCallEstimateCreateNft from './contractCallEstimateCreateNft.js';
import * as contractCallEstimateCreateFungibleToken from './contractCallEstimateCreateFungibleToken.js';
import * as contractCallEstimateTokenDissociate from './contractCallEstimateDissociateToken.js';
import * as contractCallEstimateApprove from './contractCallEstimateApprove.js';
import * as contractCallEstimateApproveNft from './contractCallEstimateApproveNft.js';
import * as contractCallEstimateAssociateTokens from './contractCallEstimateAssociateTokens.js';
import * as contractCallEstimateDissociateTokens from './contractCallEstimateDissociateTokens.js';
import * as contractCallEstimateERCApprove from './contractCallEstimateERCApprove.js';
import * as contractCallEstimateMintNft from './contractCallEstimateMintNft.js';
import * as contractCallEstimateReadStorage from './contractCallEstimateReadStorage.js';
import * as contractCallEstimateSetApprovalForAll from './contractCallEstimateSetApprovalForAll.js';
import * as contractCallEstimateFreezeToken from './contractCallEstimateFreezeToken.js';
import * as contractCallEstimateFreezeNft from './contractCallEstimateFreezeNft.js';
import * as contractCallEstimateUnfreezeToken from './contractCallEstimateUnfreezeToken.js';
import * as contractCallEstimateUnfreezeNft from './contractCallEstimateUnfreezeNft.js';
import * as contractCallEstimateTransferToken from './contractCallEstimateTransferToken.js';
import * as contractCallEstimateTransferNft from './contractCallEstimateTransferNft.js';
import * as contractCallPrecompileApprove from './modificationTests/contractCallPrecompileApprove.js';
import * as contractCallPrecompileAssociate from './modificationTests/contractCallPrecompileAssociate.js';
import * as contractCallPrecompileCryptoTransferHbars from './modificationTests/contractCallPrecompileCryptoTransferHbars.js';
import * as contractCallPrecompileCryptoTransferToken from './modificationTests/contractCallPrecompileCryptoTransferToken.js';
import * as contractCallPrecompileDeleteToken from './modificationTests/contractCallPrecompileDeleteToken.js';
import * as contractCallPrecompileDissociate from './modificationTests/contractCallPrecompileDissociate.js';
import * as contractCallPrecompileMintToken from './modificationTests/contractCallPrecompileMintToken.js';
import * as contractCallPrecompileNestedAssociate from './modificationTests/contractCallPrecompileNestedAssociate.js';
import * as contractCallPrecompileTransferFungibleToken from './modificationTests/contractCallPrecompileTransferFungibleToken.js';
import * as contractCallRedirectApprove from './modificationTests/contractCallRedirectApprove.js';
import * as contractCallRedirectApproveStateOverrides from './modificationTests/contractCallRedirectApproveStateOverrides.js';
import * as contractCallComplexFunctionTokenLifecycle from './complex-functions/contractCallComplexFunctionsTokenLifecycle.js';
import * as contractCallComplexFunctionNFTLifecycle from './complex-functions/contractCallComplexFunctionsNFTLifecycle.js';
import * as opcodesAllDisabled from './opcodes/opcodesAllDisabled.js';
import * as opcodesAllEnabled from './opcodes/opcodesAllEnabled.js';
import * as prestateAllDisabled from './prestate/prestateAllDisabled.js';
import * as prestateAllEnabled from './prestate/prestateAllEnabled.js';
import * as simulateAllDisabled from './simulate/simulateAllDisabled.js';
import * as simulateAllEnabled from './simulate/simulateAllEnabled.js';
import * as trafficReplay from './traffic-replay/trafficReplay.js';
import * as rampUp from './rampUp.js';

// add test modules here
const tests = {
  contractCallAllowance,
  contractCallApprovedForAll,
  contractCallBalance,
  contractCallIsFrozen,
  contractCallNonFungibleTokenInfo,
  contractCallTokenInfo,
  rampUp,
};

if (__ENV.RUN_FULL_COVERAGE_TESTS === 'true') {
  Object.assign(tests, {
    contractCallApproved,
    contractCallBalanceOf,
    contractCallDecimals,
    contractCallFungibleTokenInfo,
    contractCallIdentifier,
    contractCallIsKyc,
    contractCallIsToken,
    contractCallMultiply,
    contractCallName,
    contractCallOwnerOf,
    contractCallReceive,
    contractCallSender,
    contractCallSymbol,
    contractCallTokenCustomFees,
    contractCallTokenDefaultFreezeStatus,
    contractCallTokenDefaultKycStatus,
    contractCallTokenExpiryInfo,
    contractCallTokenKey,
    contractCallTokenType,
    contractCallTokenURI,
    contractCallTotalSupply,
  });
}

if (__ENV.RUN_ESTIMATE_TESTS !== 'false') {
  Object.assign(tests, {
    contractCallEstimateFungibleTokenCustomFees,
    contractCallEstimateNftCustomFees,
    contractCallEstimateTokenDissociate,
    contractCallEstimateApprove,
    contractCallEstimateApproveNft,
    contractCallEstimateAssociateTokens,
    contractCallEstimateMintNft,
    contractCallEstimateReadStorage,
    contractCallEstimateSetApprovalForAll,
    contractCallEstimateFreezeToken,
    contractCallEstimateUnfreezeNft,
    contractCallEstimateTransferToken,
    contractCallEstimateTransferNft,
  });

  if (__ENV.RUN_FULL_COVERAGE_TESTS === 'true') {
    Object.assign(tests, {
      contractCallEstimateCreateNft,
      contractCallEstimateCreateFungibleToken,
      contractCallEstimateDissociateTokens,
      contractCallEstimateERCApprove,
      contractCallEstimateFreezeNft,
      contractCallEstimateUnfreezeToken,
    });
  }
}

if (__ENV.RUN_MODIFICATION_TESTS !== 'false') {
  Object.assign(tests, {
    contractCallPrecompileCryptoTransferHbars,
    contractCallPrecompileCryptoTransferToken,
    contractCallPrecompileDeleteToken,
    contractCallPrecompileNestedAssociate,
    contractCallRedirectApprove,
  });

  if (__ENV.RUN_FULL_COVERAGE_TESTS === 'true') {
    Object.assign(tests, {
      contractCallPrecompileApprove,
      contractCallPrecompileAssociate,
      contractCallPrecompileDissociate,
      contractCallPrecompileMintToken,
      contractCallPrecompileTransferFungibleToken,
    });
  }
}

if (__ENV.RUN_STATE_OVERRIDES_TESTS !== 'false') {
  Object.assign(tests, {
    contractCallRedirectApproveStateOverrides,
  });
}

if (__ENV.RUN_COMPLEX_TESTS !== 'false') {
  Object.assign(tests, {
    contractCallComplexFunctionTokenLifecycle,
    contractCallComplexFunctionNFTLifecycle,
  });
}

if (__ENV.RUN_OPCODE_TESTS !== 'false' && __ENV.TRANSACTION_IDS) {
  Object.assign(tests, {
    opcodesAllDisabled,
    opcodesAllEnabled,
  });
}

if (__ENV.RUN_PRESTATE_TESTS !== 'false' && __ENV.TRANSACTION_IDS) {
  Object.assign(tests, {
    prestateAllDisabled,
    prestateAllEnabled,
  });
}

if (__ENV.RUN_SIMULATE_TESTS !== 'false') {
  Object.assign(tests, {
    simulateAllDisabled,
    simulateAllEnabled,
  });
}

if (__ENV.RUN_TRAFFIC_REPLAY !== 'false' && __ENV.GITHUB_URL_TRAFFIC_REPLAY_FILE) {
  Object.assign(tests, {
    trafficReplay,
  });
}

// This method is executed only once regarding of the VUs count.
export function setup() {
  if (__ENV.RUN_TRAFFIC_REPLAY !== 'false' && __ENV.GITHUB_URL_TRAFFIC_REPLAY_FILE) {
    console.log(`Downloading the traffic replay file from github.`);
    const res = http.get(__ENV.GITHUB_URL_TRAFFIC_REPLAY_FILE);
    if (res.status !== 200) {
      throw new Error(`Could not fetch input file. Status: ${res.status}`);
    }
    const trafficReplayRequests = trafficReplay.parseRequests(res.body);
    console.log(`Parsed ${trafficReplayRequests.length} traffic replay requests.`);
    return {trafficReplayRequests};
  }
  return [];
}

const {funcs, options, scenarioDurationGauge, scenarios} = getSequentialTestScenarios(tests, 'WEB3');

export {funcs, options, scenarioDurationGauge, scenarios};
