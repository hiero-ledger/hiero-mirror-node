// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.common.collect.Range;
import lombok.RequiredArgsConstructor;
import org.hiero.mirror.common.domain.entity.CryptoAllowance;
import org.hiero.mirror.common.domain.entity.EntityId;
import org.hiero.mirror.web3.Web3IntegrationTest;
import org.junit.jupiter.api.Test;

@RequiredArgsConstructor
class CryptoAllowanceRepositoryTest extends Web3IntegrationTest {
    private final CryptoAllowanceRepository cryptoAllowanceRepository;

    private long htsContractId() {
        return systemEntity.hederaTokenServiceContract().getId();
    }

    @Test
    void findByOwnerAndApprovedForAllIsTrue() {
        final var allowance = domainBuilder.cryptoAllowance().persist();

        assertThat(cryptoAllowanceRepository.findByOwner(allowance.getOwner()))
                .hasSize(1)
                .contains(allowance);
    }

    @Test
    void findByOwnerCachesEmptyResult() {
        final var owner = domainBuilder.id();
        assertThat(cryptoAllowanceRepository.findByOwner(owner)).isEmpty();

        domainBuilder.cryptoAllowance().customize(a -> a.owner(owner)).persist();

        assertThat(cryptoAllowanceRepository.findByOwner(owner)).isEmpty();
    }

    @Test
    void findByOwnerAndTimestampLessThanBlockTimestamp() {
        final var allowance = domainBuilder.cryptoAllowance().persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(
                                allowance.getOwner(), allowance.getTimestampLower() + 1, htsContractId())
                        .get(0))
                .isEqualTo(allowance);
    }

    @Test
    void findByOwnerAndTimestampEqualToBlockTimestamp() {
        final var allowance = domainBuilder.cryptoAllowance().persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(allowance.getOwner(), allowance.getTimestampLower(), htsContractId())
                        .get(0))
                .isEqualTo(allowance);
    }

    @Test
    void findByOwnerAndTimestampGreaterThanBlockTimestamp() {
        final var allowance = domainBuilder.cryptoAllowance().persist();

        assertThat(cryptoAllowanceRepository.findByOwnerAndTimestamp(
                        allowance.getOwner(), allowance.getTimestampLower() - 1, htsContractId()))
                .isEmpty();
    }

    @Test
    void findByOwnerAndTimestampHistoricalLessThanBlockTimestamp() {
        final var allowanceHistory = domainBuilder.cryptoAllowanceHistory().persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(
                                allowanceHistory.getOwner(), allowanceHistory.getTimestampLower() + 1, htsContractId())
                        .get(0))
                .usingRecursiveComparison()
                .isEqualTo(allowanceHistory);
    }

    @Test
    void findByOwnerAndTimestampHistoricalEqualToBlockTimestamp() {
        final var allowanceHistory = domainBuilder.cryptoAllowanceHistory().persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(
                                allowanceHistory.getOwner(), allowanceHistory.getTimestampLower(), htsContractId())
                        .get(0))
                .usingRecursiveComparison()
                .isEqualTo(allowanceHistory);
    }

    @Test
    void findByOwnerAndTimestampHistoricalGreaterThanBlockTimestamp() {
        final var allowanceHistory = domainBuilder.cryptoAllowanceHistory().persist();

        assertThat(cryptoAllowanceRepository.findByOwnerAndTimestamp(
                        allowanceHistory.getOwner(), allowanceHistory.getTimestampLower() - 1, htsContractId()))
                .isEmpty();
    }

    @Test
    void findByOwnerAndTimestampHistoricalReturnsLatestEntry() {
        long owner = 1L;
        long spender = 2L;
        final var allowanceHistory1 = domainBuilder
                .cryptoAllowanceHistory()
                .customize(a -> a.owner(owner).spender(spender))
                .persist();

        final var allowanceHistory2 = domainBuilder
                .cryptoAllowanceHistory()
                .customize(a -> a.owner(owner).spender(spender))
                .persist();

        final var latestTimestamp =
                Math.max(allowanceHistory1.getTimestampLower(), allowanceHistory2.getTimestampLower());

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(allowanceHistory1.getOwner(), latestTimestamp + 1, htsContractId())
                        .get(0))
                .returns(latestTimestamp, CryptoAllowance::getTimestampLower);
    }

    @Test
    void findByOwnerAndTimestampWithTransferHappyPath() {
        long spender = 1L;
        long ownerId = 2L;
        long cryptoAllowanceTimestamp = System.currentTimeMillis();
        long cryptoTransferTimestamp = cryptoAllowanceTimestamp + 1;
        long blockTimestamp = cryptoAllowanceTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.spender(spender)
                        .owner(ownerId)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // allowance history
        domainBuilder
                .cryptoAllowanceHistory()
                .customize(a -> a.spender(spender + 1)
                        .owner(ownerId)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // cryptoTransfer
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        // another cryptoTransfer
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender + 1))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        var result = cryptoAllowanceRepository.findByOwnerAndTimestamp(
                allowance.getOwner(), blockTimestamp, htsContractId());
        assertThat(result).hasSize(2);
        assertThat(result.get(0)).returns(2L, CryptoAllowance::getAmount);
        assertThat(result.get(1)).returns(2L, CryptoAllowance::getAmount);
    }

    @Test
    void findByOwnerAndTimestampWithTransferMultipleEntries() {
        long spender = 1L;
        long ownerId = 2L;
        long cryptoAllowanceTimestamp = System.currentTimeMillis();
        long cryptoTransferTimestamp = cryptoAllowanceTimestamp + 1;
        long blockTimestamp = cryptoAllowanceTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.spender(spender)
                        .owner(ownerId)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // allowance history
        domainBuilder
                .cryptoAllowanceHistory()
                .customize(a -> a.spender(spender + 1)
                        .owner(ownerId)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // crypto transfer
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        // another crypto transfer
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        // yet another crypto transfer
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender + 1))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        var result = cryptoAllowanceRepository.findByOwnerAndTimestamp(
                allowance.getOwner(), blockTimestamp, htsContractId());
        assertThat(result).hasSize(2);
        assertThat(result.get(0)).returns(1L, CryptoAllowance::getAmount);
        assertThat(result.get(1)).returns(2L, CryptoAllowance::getAmount);
    }

    @Test
    void findByOwnerAndTimestampWithContractInitiatedTransfer() {
        final long spender = domainBuilder.id();
        final long ownerId = domainBuilder.id();
        final long relayer = domainBuilder.id();
        final long cryptoAllowanceTimestamp = System.currentTimeMillis();
        final long cryptoTransferTimestamp = cryptoAllowanceTimestamp + 1;
        final long blockTimestamp = cryptoAllowanceTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.spender(spender)
                        .owner(ownerId)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // approved transfer initiated by the contract(payer is the relayer (!= spender))
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(relayer))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        // HTS contract result at the same timestamp identifies the spending contract via sender_id
        domainBuilder
                .contractResult()
                .customize(c -> c.contractId(htsContractId())
                        .senderId(EntityId.of(spender))
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(allowance.getOwner(), blockTimestamp, htsContractId())
                        .get(0))
                .returns(2L, CryptoAllowance::getAmount);
    }

    @Test
    void findByOwnerAndTimestampWithNonHtsContractResultAttributesToPayer() {
        final long spender = domainBuilder.id();
        final long ownerId = domainBuilder.id();
        final long cryptoAllowanceTimestamp = System.currentTimeMillis();
        final long cryptoTransferTimestamp = cryptoAllowanceTimestamp + 1;
        final long blockTimestamp = cryptoAllowanceTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.spender(spender)
                        .owner(ownerId)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // direct spend by the spender: payer is the spender
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        // a contract result for a non-HTS contract at the same timestamp must not change the attribution
        domainBuilder
                .contractResult()
                .customize(c -> c.senderId(EntityId.of(domainBuilder.id())).consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(allowance.getOwner(), blockTimestamp, htsContractId())
                        .get(0))
                .returns(2L, CryptoAllowance::getAmount);
    }

    @Test
    void findByOwnerAndTimestampReproducesMcveHbarContractSpend() {
        final long spendOnBehalfContract = domainBuilder.id();
        final long owner = domainBuilder.id();
        final long relayerEoa = domainBuilder.id(); // EOA that submitted the contract call (tx payer)
        final long grantedTinybars = 500_000_000L;
        final long spentTinybars = 100_000_000L;
        final long expectedRemaining = 400_000_000L;

        final long approvalTimestamp = System.currentTimeMillis();
        final long spendTimestamp = approvalTimestamp + 1;
        final long blockTimestamp = approvalTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.spender(spendOnBehalfContract)
                        .owner(owner)
                        .amountGranted(grantedTinybars)
                        .timestampRange(Range.atLeast(approvalTimestamp)))
                .persist();

        // approved crypto transfer debiting the owner; payer is the EOA relayer, not the spender
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(owner)
                        .payerAccountId(EntityId.of(relayerEoa))
                        .amount(-spentTinybars)
                        .isApproval(true)
                        .consensusTimestamp(spendTimestamp))
                .persist();

        // HTS contract_result whose sender_id is the SpendOnBehalf contract
        domainBuilder
                .contractResult()
                .customize(c -> c.contractId(htsContractId())
                        .senderId(EntityId.of(spendOnBehalfContract))
                        .consensusTimestamp(spendTimestamp))
                .persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(allowance.getOwner(), blockTimestamp, htsContractId())
                        .get(0))
                .returns(expectedRemaining, CryptoAllowance::getAmount);
    }

    @Test
    void findByOwnerAndTimestampWithDirectAndContractInitiatedTransfers() {
        final long spender = domainBuilder.id();
        final long ownerId = domainBuilder.id();
        final long relayer = domainBuilder.id();
        final long cryptoAllowanceTimestamp = System.currentTimeMillis();
        final long directSpendTimestamp = cryptoAllowanceTimestamp + 1;
        final long contractSpendTimestamp = cryptoAllowanceTimestamp + 2;
        final long blockTimestamp = cryptoAllowanceTimestamp + 3;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.spender(spender)
                        .owner(ownerId)
                        .amountGranted(5L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // direct spend by the spender: payer is the spender
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender))
                        .amount(-1)
                        .isApproval(true)
                        .consensusTimestamp(directSpendTimestamp))
                .persist();

        // contract-initiated spend by the same spender: payer is the relayer, contract_result carries the spender
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(relayer))
                        .amount(-2)
                        .isApproval(true)
                        .consensusTimestamp(contractSpendTimestamp))
                .persist();
        domainBuilder
                .contractResult()
                .customize(c -> c.contractId(htsContractId())
                        .senderId(EntityId.of(spender))
                        .consensusTimestamp(contractSpendTimestamp))
                .persist();

        // both spends are subtracted: 5 - 1 - 2 = 2
        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(allowance.getOwner(), blockTimestamp, htsContractId())
                        .get(0))
                .returns(2L, CryptoAllowance::getAmount);
    }

    @Test
    void findByOwnerAndTimestampWithTransferAfterBlockTimestamp() {
        long spender = 1L;
        long owner = 2L;
        long cryptoAllowanceTimestamp = System.currentTimeMillis();
        long blockTimestamp = cryptoAllowanceTimestamp + 1;
        long cryptoTransferTimestamp = cryptoAllowanceTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.owner(owner)
                        .spender(spender)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // This transfer should not be selected and the amount should not be subtracted from the allowance.
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(owner)
                        .payerAccountId(EntityId.of(spender))
                        .amount(-1)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        assertThat(cryptoAllowanceRepository
                        .findByOwnerAndTimestamp(allowance.getOwner(), blockTimestamp, htsContractId())
                        .get(0))
                .returns(3L, CryptoAllowance::getAmount);
    }

    @Test
    void findByOwnerAndTimestampWithAmountGrantedZeroReturnsEmpty() {
        long owner = 1L;
        long cryptoAllowanceTimestamp = System.currentTimeMillis();
        long blockTimestamp = cryptoAllowanceTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(
                        a -> a.owner(owner).amountGranted(0L).timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        assertThat(cryptoAllowanceRepository.findByOwnerAndTimestamp(
                        allowance.getOwner(), blockTimestamp, htsContractId()))
                .isEmpty();
    }

    @Test
    void findByOwnerAndTimestampRevokedAfterBlockNotResurrected() {
        final long owner = domainBuilder.entityId().getId();
        final long spender = domainBuilder.entityId().getId();
        final long grantedStart = domainBuilder.timestamp();
        final long revokeTimestamp = grantedStart + 100L;

        // The allowance was granted in the past and then revoked (current row amountGranted=0) at revokeTimestamp.
        domainBuilder
                .cryptoAllowanceHistory()
                .customize(a -> a.owner(owner)
                        .spender(spender)
                        .amount(100L)
                        .amountGranted(100L)
                        .timestampRange(Range.closedOpen(grantedStart, revokeTimestamp)))
                .persist();
        domainBuilder
                .cryptoAllowance()
                .customize(a -> a.owner(owner)
                        .spender(spender)
                        .amount(0L)
                        .amountGranted(0L)
                        .timestampRange(Range.atLeast(revokeTimestamp)))
                .persist();

        // Before the revocation the allowance is returned.
        assertThat(cryptoAllowanceRepository.findByOwnerAndTimestamp(owner, grantedStart, htsContractId()))
                .hasSize(1);

        // At and after the revocation it must not be resurrected from the stale granted history row.
        assertThat(cryptoAllowanceRepository.findByOwnerAndTimestamp(owner, revokeTimestamp, htsContractId()))
                .isEmpty();
        assertThat(cryptoAllowanceRepository.findByOwnerAndTimestamp(owner, revokeTimestamp + 50L, htsContractId()))
                .isEmpty();
    }

    @Test
    void findByOwnerAndTimestampWithFullTransferReturnsEmpty() {
        long spender = 1L;
        long ownerId = 2L;
        long cryptoAllowanceTimestamp = System.currentTimeMillis();
        long cryptoTransferTimestamp = cryptoAllowanceTimestamp + 1;
        long blockTimestamp = cryptoAllowanceTimestamp + 2;

        final var allowance = domainBuilder
                .cryptoAllowance()
                .customize(a -> a.spender(spender)
                        .owner(ownerId)
                        .amountGranted(3L)
                        .timestampRange(Range.atLeast(cryptoAllowanceTimestamp)))
                .persist();

        // crypto transfer
        domainBuilder
                .cryptoTransfer()
                .customize(c -> c.entityId(ownerId)
                        .payerAccountId(EntityId.of(spender))
                        .amount(-3)
                        .isApproval(true)
                        .consensusTimestamp(cryptoTransferTimestamp))
                .persist();

        assertThat(cryptoAllowanceRepository.findByOwnerAndTimestamp(
                        allowance.getOwner(), blockTimestamp, htsContractId()))
                .isEmpty();
    }
}
