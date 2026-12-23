// SPDX-License-Identifier: Apache-2.0
pragma solidity ^0.8.0;

// Reaches HTS mintToken directly or through a proxy -> implementation -> library chain of DELEGATECALLs, returning the
// HTS response code instead of reverting so that tests can assert on it.
contract DelegatedMint {
    address constant HTS = address(0x167);

    function mintDirect(address token, int64 amount) public returns (int64 responseCode) {
        (bool success, bytes memory result) = HTS.call(
            abi.encodeWithSignature("mintToken(address,int64,bytes[])", token, amount, new bytes[](0)));
        require(success && result.length >= 32, "HTS call failed");
        int256 code;
        assembly {
            code := mload(add(result, 32))
        }
        responseCode = int64(code);
    }

    function mintVia(address lib, address token, int64 amount) public returns (int64) {
        (bool success, bytes memory result) = lib.delegatecall(
            abi.encodeWithSelector(this.mintDirect.selector, token, amount));
        require(success, "library delegatecall failed");
        return abi.decode(result, (int64));
    }

    function mintNested(address implementation, address lib, address token, int64 amount) external returns (int64) {
        (bool success, bytes memory result) = implementation.delegatecall(
            abi.encodeWithSelector(this.mintVia.selector, lib, token, amount));
        require(success, "implementation delegatecall failed");
        return abi.decode(result, (int64));
    }
}
