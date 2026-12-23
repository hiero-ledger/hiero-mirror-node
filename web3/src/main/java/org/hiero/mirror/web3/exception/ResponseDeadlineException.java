// SPDX-License-Identifier: Apache-2.0

package org.hiero.mirror.web3.exception;

import java.io.Serial;

public class ResponseDeadlineException extends Web3Exception {

    @Serial
    private static final long serialVersionUID = 6140287753190462831L;

    public ResponseDeadlineException(String message) {
        super(message);
    }
}
