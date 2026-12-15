// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.importer.downloader.block.tss;

import com.hedera.cryptography.tss.TSS;
import jakarta.inject.Named;
import lombok.CustomLog;
import lombok.RequiredArgsConstructor;
import org.apache.commons.codec.binary.Hex;
import org.hiero.mirror.common.domain.tss.Ledger;
import org.hiero.mirror.importer.exception.SignatureVerificationException;
import org.hiero.mirror.importer.repository.LedgerRepository;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@CustomLog
@Named
@NullMarked
@RequiredArgsConstructor
final class TssVerifierImpl implements TssVerifier {

    private @Nullable Ledger ledger;
    private @Nullable Ledger ledgerConfig;
    private @Nullable Ledger ledgerOnChain;
    private final LedgerRepository ledgerRepository;

    @Override
    public synchronized void setLedger(final Ledger ledger, final boolean fromConfig) {
        if (fromConfig) {
            ledgerConfig = ledger;
        } else {
            ledgerOnChain = ledger;
        }

        this.ledger = null;
    }

    @Override
    public synchronized void verify(final long blockNumber, final byte[] message, final byte[] signature) {
        final var ledgerId = getLedger().getLedgerId();
        if (!TSS.verifyTSS(ledgerId, signature, message)) {
            if (log.isDebugEnabled()) {
                log.debug(
                        "Failed to verify TSS signature for block {}: ledgerId={}, message={}, signature={}",
                        blockNumber,
                        Hex.encodeHexString(ledgerId),
                        Hex.encodeHexString(message),
                        Hex.encodeHexString(signature));
            }

            throw new SignatureVerificationException("TSS signature verification failed for block " + blockNumber);
        }
    }

    private Ledger getLedger() {
        if (ledger != null) {
            return ledger;
        }

        // Don't cache a missing ledger, so one later persisted by the parser can be picked up. If there's something
        // wrong and none of the sources can provide a ledger, the slowdown from the repeated repository calls is of a
        // lesser concern.
        final var resolved = ledgerOnChain != null
                ? ledgerOnChain
                : ledgerRepository.findLatest().orElse(ledgerConfig);
        if (resolved == null) {
            throw new IllegalStateException("Ledger id not found");
        }

        ledger = resolved;
        return resolved;
    }
}
