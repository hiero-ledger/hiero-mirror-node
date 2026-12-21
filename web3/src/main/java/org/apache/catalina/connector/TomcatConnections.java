// SPDX-License-Identifier: Apache-2.0

package org.apache.catalina.connector;

import org.apache.coyote.ActionCode;

/**
 * Closes the current Tomcat connection. {@link ResponseFacade} keeps the Catalina response in a protected field, and
 * that response is what can mark the connection to close without finishing the body.
 */
public final class TomcatConnections {

    private TomcatConnections() {}

    public static void closeNow(final ResponseFacade facade) {
        final var response = facade.response;
        if (response != null) {
            response.getCoyoteResponse().action(ActionCode.CLOSE_NOW, null);
        }
    }
}
