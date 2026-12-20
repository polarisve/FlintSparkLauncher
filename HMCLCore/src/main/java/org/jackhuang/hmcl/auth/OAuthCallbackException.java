/*
 * Hello Minecraft! Launcher
 * Copyright (C) 2021  huangyuhui <huanghongxun2008@126.com> and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.jackhuang.hmcl.auth;

import org.jetbrains.annotations.Nullable;

/// FSL: a failure while waiting for the browser to redirect back to the local callback server.
///
/// It carries a machine readable [Reason], so the UI can tell "the user cancelled the sign-in"
/// apart from "the launcher cannot reach the network" and show a proper message instead of a
/// fake network error.
public class OAuthCallbackException extends AuthenticationException {

    /// What went wrong while waiting for the browser callback.
    public enum Reason {
        /// The user cancelled the sign-in on the browser page.
        ACCESS_DENIED,
        /// Microsoft answered the callback with another OAuth error code.
        AUTHORIZATION_FAILED,
        /// The `state` value of the callback did not match the one this session sent.
        STATE_MISMATCH,
        /// The callback did not carry an authorization code at all.
        MISSING_CODE,
        /// Nothing came back from the browser before the deadline.
        TIMEOUT,
        /// The local callback server could not bind any of the known ports.
        SERVER_BIND_FAILED,
    }

    private final Reason reason;

    /// The OAuth `error` value returned by Microsoft, if any.
    private final @Nullable String errorCode;

    /// Extra information for the reason, such as the port range or the OAuth description.
    private final @Nullable String detail;

    public OAuthCallbackException(Reason reason) {
        this(reason, null, null, null);
    }

    public OAuthCallbackException(Reason reason, @Nullable String errorCode, @Nullable String detail) {
        this(reason, errorCode, detail, null);
    }

    public OAuthCallbackException(Reason reason, @Nullable String errorCode, @Nullable String detail,
                                  @Nullable Throwable cause) {
        super(buildMessage(reason, errorCode, detail), cause);
        this.reason = reason;
        this.errorCode = errorCode;
        this.detail = detail;
    }

    public Reason getReason() {
        return reason;
    }

    public @Nullable String getErrorCode() {
        return errorCode;
    }

    public @Nullable String getDetail() {
        return detail;
    }

    private static String buildMessage(Reason reason, @Nullable String errorCode, @Nullable String detail) {
        StringBuilder builder = new StringBuilder("OAuth callback failed: ").append(reason);
        if (errorCode != null) {
            builder.append(", error=").append(errorCode);
        }
        if (detail != null) {
            builder.append(", ").append(detail);
        }
        return builder.toString();
    }
}
