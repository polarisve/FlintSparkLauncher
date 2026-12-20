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
package org.jackhuang.hmcl.game;

import fi.iki.elonen.NanoHTTPD;
import org.jackhuang.hmcl.auth.AuthenticationException;
import org.jackhuang.hmcl.auth.OAuth;
import org.jackhuang.hmcl.auth.OAuthCallbackException;
import org.jackhuang.hmcl.event.Event;
import org.jackhuang.hmcl.event.EventManager;
import org.jackhuang.hmcl.theme.Themes;
import org.jackhuang.hmcl.util.FslWebComponent;
import org.jackhuang.hmcl.util.StringUtils;
import org.jackhuang.hmcl.util.io.IOUtils;
import org.jackhuang.hmcl.util.io.JarUtils;
import org.jackhuang.hmcl.util.io.NetworkUtils;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.jackhuang.hmcl.util.Lang.mapOf;
import static org.jackhuang.hmcl.util.Lang.thread;
import static org.jackhuang.hmcl.util.i18n.I18n.i18n;
import static org.jackhuang.hmcl.util.logging.Logger.LOG;

public final class OAuthServer extends NanoHTTPD implements OAuth.Session {
    /// FSL: ports the local callback server tries to bind, in order.
    private static final int[] PORTS = {29111, 29112, 29113, 29114, 29115};

    /// FSL: human readable form of [#PORTS], shown to the user when every port is taken.
    private static final String PORT_RANGE = "29111-29115";

    /// FSL: how long the launcher waits for the browser to come back before giving up.
    private static final int WAIT_FOR_TIMEOUT_SECONDS = 180;

    private final int port;
    private final CompletableFuture<String> future = new CompletableFuture<>();
    private final String codeVerifier;
    private final String state;

    public static String lastlyOpenedURL;

    private String idToken;

    private OAuthServer(int port) {
        super("localhost", port);

        this.port = port;

        var encoder = Base64.getUrlEncoder().withoutPadding();
        var random = new SecureRandom();

        {
            // https://datatracker.ietf.org/doc/html/rfc6749#section-4.1.1
            // https://datatracker.ietf.org/doc/html/rfc6749#section-10.12
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            this.state = encoder.encodeToString(bytes);
        }

        {
            // https://datatracker.ietf.org/doc/html/rfc7636#section-4.1
            byte[] bytes = new byte[64];
            random.nextBytes(bytes);
            this.codeVerifier = encoder.encodeToString(bytes);
        }
    }

    @Override
    public String getCodeVerifier() {
        return codeVerifier;
    }

    @Override
    public String getState() {
        return state;
    }

    @Override
    public String getRedirectURI() {
        // FSL: the redirect URI is now the root path, so Azure only has to register
        // http://localhost/ and the port fallback does not change the registered URI.
        return String.format("http://localhost:%d/", port);
    }

    @Override
    public String waitFor() throws InterruptedException, ExecutionException {
        try {
            return future.get(WAIT_FOR_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            LOG.warning("Timed out after " + WAIT_FOR_TIMEOUT_SECONDS + " seconds waiting for the browser callback");
            OAuthCallbackException failure =
                    new OAuthCallbackException(OAuthCallbackException.Reason.TIMEOUT, null, null, e);
            future.completeExceptionally(failure);
            throw new ExecutionException(failure);
        }
    }

    @Override
    public String getIdToken() {
        return idToken;
    }

    @Override
    public Response serve(IHTTPSession session) {
        // FSL: the redirect URI is the root path now, so the browser asks for "/".
        // "/auth-response" is still accepted, so a redirect URI registered in Azure
        // before this change keeps working during the transition.
        String uri = session.getUri();
        if (!"/".equals(uri) && !"/auth-response".equals(uri) && !"".equals(uri)) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_HTML, "");
        }

        if (session.getMethod() == Method.POST) {
            Map<String, String> files = new HashMap<>();
            try {
                session.parseBody(files);
            } catch (IOException e) {
                LOG.warning("Failed to read post data", e);
                return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_HTML, "");
            } catch (ResponseException re) {
                return newFixedLengthResponse(re.getStatus(), MIME_PLAINTEXT, re.getMessage());
            }
        } else if (session.getMethod() == Method.GET) {
            // do nothing
        } else {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_HTML, "");
        }
        String parameters = session.getQueryParameterString();

        // FSL: the root path may also be requested without any query, which must not blow up
        Map<String, String> query = StringUtils.isBlank(parameters)
                ? new HashMap<>()
                : mapOf(NetworkUtils.parseQuery(parameters));

        String code = query.get("code");
        String errorCode = query.get("error");
        String errorDescription = query.get("error_description");

        // FSL: remember the reason of the failure, so the page shows what went wrong
        // instead of always claiming that the authorization is done
        @Nullable OAuthCallbackException.Reason failure = null;

        if (errorCode != null) {
            LOG.warning("Failed to authenticate: " + errorCode
                    + (errorDescription == null ? "" : ", " + errorDescription));
            failure = "access_denied".equals(errorCode)
                    ? OAuthCallbackException.Reason.ACCESS_DENIED
                    : OAuthCallbackException.Reason.AUTHORIZATION_FAILED;
        } else if (code == null) {
            LOG.warning("Failed to authenticate: missing authorization code in parameters");
            failure = OAuthCallbackException.Reason.MISSING_CODE;
        } else if (this.state.equals(query.get("state"))) {
            idToken = query.get("id_token");
            future.complete(code);
        } else if (query.containsKey("state")) {
            LOG.warning("Failed to authenticate: invalid state in parameters");
            failure = OAuthCallbackException.Reason.STATE_MISMATCH;
        } else {
            LOG.warning("Failed to authenticate: missing state in parameters");
            failure = OAuthCallbackException.Reason.STATE_MISMATCH;
        }

        OAuthCallbackException callbackFailure = failure == null
                ? null
                : new OAuthCallbackException(failure, errorCode, errorDescription);
        if (callbackFailure != null) {
            future.completeExceptionally(callbackFailure);
        }

        String html;
        try {
            html = IOUtils.readFullyAsString(OAuthServer.class.getResourceAsStream("/assets/microsoft_auth.html"))
                    .replace("%style%", Themes.getTheme().toColorScheme().toStyleSheet().replace("-monet", "--monet"))
                    .replace("%lang%", Locale.getDefault().toLanguageTag())
                    .replace("%success%", callbackFailure == null
                            ? i18n("message.success")
                            : i18n("account.methods.microsoft.callback.failed"))
                    .replace("%ok%", i18n("button.ok"))
                    .replace("%close_page%", callbackFailure == null
                            ? i18n("account.methods.microsoft.close_page")
                            : localizeCallbackFailure(callbackFailure));
        } catch (IOException e) {
            LOG.error("Failed to load html", e);
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_HTML, "");
        }
        thread(() -> {
            try {
                Thread.sleep(1000);
                stop();
            } catch (InterruptedException e) {
                LOG.error("Failed to sleep for 1 second");
            }
        });
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=UTF-8", html);
    }

    @Override
    public void close() {
        if (!future.isDone())
            future.completeExceptionally(new AuthenticationException("OAuth server is closing"));
        stop();
    }

    /// FSL: turns a callback failure into a localized message, used by both the page shown in the
    /// browser and the login pane, so the user never sees "failed to connect to the authentication
    /// server" when the sign-in was simply cancelled or timed out.
    ///
    /// @param exception the failure reported by this server
    /// @return the localized explanation
    public static String localizeCallbackFailure(OAuthCallbackException exception) {
        switch (exception.getReason()) {
            case ACCESS_DENIED:
                return i18n("account.methods.microsoft.error.authorization_denied");
            case AUTHORIZATION_FAILED:
                return i18n("account.methods.microsoft.error.authorization_failed",
                        exception.getErrorCode() != null ? exception.getErrorCode() : "unknown");
            case STATE_MISMATCH:
                return i18n("account.methods.microsoft.error.state_mismatch");
            case MISSING_CODE:
                return i18n("account.methods.microsoft.error.missing_code");
            case TIMEOUT:
                return i18n("account.methods.microsoft.error.authorization_timeout");
            case SERVER_BIND_FAILED:
                return i18n("account.methods.microsoft.error.callback_server_failed",
                        exception.getDetail() != null ? exception.getDetail() : PORT_RANGE);
            default:
                return i18n("account.methods.microsoft.error.unexpected");
        }
    }

    public static class Factory implements OAuth.Callback {
        public final EventManager<GrantDeviceCodeEvent> onGrantDeviceCode = new EventManager<>();
        public final EventManager<LoginCompletedDeviceCodeEvent> onLoginCompletedDeviceCode = new EventManager<>();
        public final EventManager<OpenBrowserEvent> onOpenBrowserAuthorizationCode = new EventManager<>();
        public final EventManager<OpenBrowserEvent> onOpenBrowserDevice = new EventManager<>();
        /// FSL: fired when a step of the login (token exchange, Xbox, Minecraft...) starts.
        public final EventManager<LoginStageEvent> onLoginStage = new EventManager<>();

        /// FSL: when the previous login stage started, in nanoseconds, used for timing logs.
        private volatile long lastStageStart;

        /// FSL: the previous login stage, or `null` before the first one.
        private volatile OAuth.@Nullable LoginStage lastStage;

        /// FSL: the pending embedded-login session, or `null` when none is in progress.
        private final AtomicReference<@Nullable NativeClientOAuthSession> nativeSession = new AtomicReference<>();

        /// FSL: when `true`, the localhost callback server is used even if `javafx.web` is
        /// available, so the user can complete the login in the system browser.
        private volatile boolean preferBrowserCallback;

        /// FSL: see [#preferBrowserCallback]. Reset by the caller once the session is created.
        public void setPreferBrowserCallback(boolean preferBrowserCallback) {
            this.preferBrowserCallback = preferBrowserCallback;
        }

        @Override
        public OAuth.Session startServer() throws IOException, AuthenticationException {
            if (StringUtils.isBlank(getClientId())) {
                throw new MicrosoftAuthenticationNotSupportedException();
            }

            // FSL: with javafx.web available, log in through the embedded window and the
            // native client redirect URI instead of a localhost callback server, unless the
            // user explicitly chose the system browser
            if (!preferBrowserCallback && FslWebComponent.isLoaded()) {
                NativeClientOAuthSession session = new NativeClientOAuthSession(closed -> nativeSession.compareAndSet(closed, null));
                @Nullable NativeClientOAuthSession previous = nativeSession.getAndSet(session);
                if (previous != null) {
                    previous.close();
                }
                return session;
            }

            IOException exception = null;
            for (int port : PORTS) {
                try {
                    OAuthServer server = new OAuthServer(port);
                    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true);
                    return server;
                } catch (IOException e) {
                    exception = e;
                }
            }
            // FSL: do not stay silent when every port is taken, tell the user what to do
            LOG.warning("Failed to start the local callback server on ports " + PORT_RANGE, exception);
            throw new OAuthCallbackException(OAuthCallbackException.Reason.SERVER_BIND_FAILED,
                    null, PORT_RANGE, exception);
        }

        @Override
        public void grantDeviceCode(String userCode, String verificationURI) {
            onGrantDeviceCode.fireEvent(new GrantDeviceCodeEvent(this, userCode, verificationURI));
        }

        @Override
        public void onLoginStage(OAuth.LoginStage stage) {
            long now = System.nanoTime();
            OAuth.@Nullable LoginStage previous = lastStage;
            if (previous != null && stage.ordinal() > previous.ordinal()) {
                LOG.info("Microsoft login stage " + previous + " took " + (now - lastStageStart) / 1_000_000 + " ms");
            }
            lastStage = stage;
            lastStageStart = now;
            LOG.info("Microsoft login stage: " + stage);
            onLoginStage.fireEvent(new LoginStageEvent(this, stage));
        }

        @Override
        public void loginCompletedDeviceCode() {
            onLoginCompletedDeviceCode.fireEvent(new LoginCompletedDeviceCodeEvent(this));
        }

        @Override
        public void openBrowser(OAuth.GrantFlow grantFlow, String url) throws IOException {
            lastlyOpenedURL = url;

            switch (grantFlow) {
                case AUTHORIZATION_CODE -> onOpenBrowserAuthorizationCode.fireEvent(new OpenBrowserEvent(this, url));
                case DEVICE -> onOpenBrowserDevice.fireEvent(new OpenBrowserEvent(this, url));
            }
        }

        /// FSL: returns the pending embedded-login session, if any.
        ///
        /// @return the session waiting for the embedded window's redirect, or `null`
        public @Nullable NativeClientOAuthSession getNativeSession() {
            return nativeSession.get();
        }

        /// FSL: abandons the pending embedded-login session, if any.
        public void cancelNativeSession() {
            @Nullable NativeClientOAuthSession session = nativeSession.getAndSet(null);
            if (session != null) {
                session.close();
            }
        }

        @Override
        public String getClientId() {
            return System.getProperty("hmcl.microsoft.auth.id",
                    JarUtils.getAttribute("hmcl.microsoft.auth.id", ""));
        }
    }

    public static class GrantDeviceCodeEvent extends Event {
        private final String userCode;
        private final String verificationUri;

        public GrantDeviceCodeEvent(Object source, String userCode, String verificationUri) {
            super(source);
            this.userCode = userCode;
            this.verificationUri = verificationUri;
        }

        public String getUserCode() {
            return userCode;
        }

        public String getVerificationUri() {
            return verificationUri;
        }
    }

    public static class LoginCompletedDeviceCodeEvent extends Event {
        public LoginCompletedDeviceCodeEvent(Object source) {
            super(source);
        }
    }

    /// FSL: event carrying the login step that just started.
    public static class LoginStageEvent extends Event {
        /// The step that just started.
        private final OAuth.LoginStage stage;

        /// Creates the event.
        ///
        /// @param source the event source
        /// @param stage  the step that just started
        public LoginStageEvent(Object source, OAuth.LoginStage stage) {
            super(source);
            this.stage = stage;
        }

        /// Returns the step that just started.
        public OAuth.LoginStage getStage() {
            return stage;
        }
    }

    public static class OpenBrowserEvent extends Event {
        private final String url;

        public OpenBrowserEvent(Object source, String url) {
            super(source);
            this.url = url;
        }

        public String getUrl() {
            return url;
        }
    }

    public static class MicrosoftAuthenticationNotSupportedException extends AuthenticationException {
    }
}
