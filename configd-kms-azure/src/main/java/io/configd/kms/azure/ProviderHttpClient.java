package io.configd.kms.azure;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.http.jdk.httpclient.JdkHttpClientBuilder;
import com.azure.core.util.Configuration;
import com.azure.core.util.Context;

import io.configd.common.kms.JdkHttpClientSwitches;

import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.concurrent.Executor;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * The one HTTP client every request of one provider operation goes through: Key Vault, the Entra ID token endpoint
 * and the managed-identity endpoint alike. It is azure-core's JDK client built on a {@link java.net.http.HttpClient}
 * this class owns, so that:
 * <ul>
 *   <li>no ambient proxy is ever used: the JDK client would otherwise take {@code ProxySelector.getDefault()}
 *       (the {@code https.proxyHost} family), and azure-core would add {@code HTTPS_PROXY} from the environment. The
 *       builder handed to azure-core ignores every proxy and authenticator it is given; only {@code proxy.url}
 *       applies;</li>
 *   <li>trust is exactly {@code tls.ca.file}, or the JDK's default trust anchors in a context built fresh, so a
 *       context installed with {@code SSLContext.setDefault} is never used;</li>
 *   <li>hostname verification is pinned on in the client's SSL parameters, which the JDK keeps even when
 *       {@code -Djdk.internal.httpclient.disableHostnameVerification} is set;</li>
 *   <li>the protocol is pinned to HTTP/1.1: the JDK's HPACK trace ({@code jdk.internal.httpclient.hpack.log.level})
 *       prints every HTTP/2 header, the bearer token included, and HTTP/1.1 never reaches it;</li>
 *   <li>at the deadline every exchange is torn down ({@code shutdownNow}) and later sends are refused, so an
 *       abandoned retry never reaches the network.</li>
 * </ul>
 */
final class ProviderHttpClient implements HttpClient, AutoCloseable {

    private final HttpClient delegate;
    private final java.net.http.HttpClient jdk;
    private volatile boolean refused;

    private ProviderHttpClient(HttpClient delegate, java.net.http.HttpClient jdk) {
        this.delegate = delegate;
        this.jdk = jdk;
    }

    static ProviderHttpClient create(AzureKeyVaultConfig cfg) {
        ProxySelector proxy = cfg.proxy() == null ? java.net.http.HttpClient.Builder.NO_PROXY
                : ProxySelector.of(InetSocketAddress.createUnresolved(cfg.proxy().getHost(), cfg.proxy().getPort()));
        SSLContext tls = sslContext(cfg);
        PinnedBuilder builder = new PinnedBuilder(java.net.http.HttpClient.newBuilder()
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .proxy(proxy)
                .sslContext(tls)
                .sslParameters(JdkHttpClientSwitches.verifyingHostnames(tls))
                .followRedirects(java.net.http.HttpClient.Redirect.NEVER));
        Duration attempt = cfg.attemptTimeout();
        HttpClient azure = new JdkHttpClientBuilder(builder)
                // Configuration.NONE: no AZURE_REQUEST_*_TIMEOUT, HTTPS_PROXY or restricted-header overrides.
                .configuration(Configuration.NONE)
                .proxy(null)
                .connectionTimeout(attempt)
                .writeTimeout(attempt)
                .responseTimeout(attempt)
                .readTimeout(attempt)
                .build();
        if (builder.built == null) {
            throw new AzureKeyVaultException("the azure-core JDK HTTP client did not build its client from the"
                    + " provider's builder");
        }
        return new ProviderHttpClient(azure, builder.built);
    }

    private static SSLContext sslContext(AzureKeyVaultConfig cfg) {
        try {
            if (cfg.caCertificates().isEmpty()) {
                // Fresh, not SSLContext.getDefault(): any code in the JVM can replace that with a trust-all one.
                return JdkHttpClientSwitches.jdkDefaultTrust();
            }
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null, null);
            int i = 0;
            for (X509Certificate cert : cfg.caCertificates()) {
                trust.setCertificateEntry("configd-azure-ca-" + i++, cert);
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(trust);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, tmf.getTrustManagers(), null);
            return ctx;
        } catch (GeneralSecurityException | IOException e) {
            throw new AzureKeyVaultException("could not build the TLS context from " + AzureKeyVaultConfig.PREFIX
                    + AzureKeyVaultConfig.TLS_CA_FILE + " [" + e.getClass().getName() + "]");
        }
    }

    @Override
    public Mono<HttpResponse> send(HttpRequest request) {
        return refused ? Mono.error(deadlinePassed()) : delegate.send(request);
    }

    @Override
    public Mono<HttpResponse> send(HttpRequest request, Context context) {
        return refused ? Mono.error(deadlinePassed()) : delegate.send(request, context);
    }

    @Override
    public HttpResponse sendSync(HttpRequest request, Context context) {
        if (refused) {
            throw new UncheckedIOException(deadlinePassed());
        }
        return delegate.sendSync(request, context);
    }

    private static IOException deadlinePassed() {
        return new IOException("the operation deadline has passed");
    }

    /** The HTTP version the underlying JDK client is pinned to; for tests. */
    java.net.http.HttpClient.Version httpVersion() {
        return jdk.version();
    }

    /** Refuses new sends and aborts every in-flight exchange. Never blocks on the exchanges it cancels. */
    @Override
    public void close() {
        refused = true;
        jdk.shutdownNow();
    }

    /**
     * Passes everything through to the JDK builder except a proxy or an authenticator, which azure-core would take
     * from its configuration; and remembers the client it builds.
     */
    private static final class PinnedBuilder implements java.net.http.HttpClient.Builder {

        private final java.net.http.HttpClient.Builder delegate;
        private java.net.http.HttpClient built;

        PinnedBuilder(java.net.http.HttpClient.Builder delegate) {
            this.delegate = delegate;
        }

        @Override
        public java.net.http.HttpClient.Builder proxy(ProxySelector proxySelector) {
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder authenticator(Authenticator authenticator) {
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder cookieHandler(CookieHandler cookieHandler) {
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder followRedirects(java.net.http.HttpClient.Redirect policy) {
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder sslContext(SSLContext sslContext) {
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder connectTimeout(Duration duration) {
            delegate.connectTimeout(duration);
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder sslParameters(SSLParameters sslParameters) {
            // Ignored, like sslContext: the parameters set before wrapping pin hostname verification.
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder executor(Executor executor) {
            delegate.executor(executor);
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder version(java.net.http.HttpClient.Version version) {
            // Ignored: HTTP/1.1 is pinned before wrapping, out of reach of the JDK's HPACK header trace.
            return this;
        }

        @Override
        public java.net.http.HttpClient.Builder priority(int priority) {
            delegate.priority(priority);
            return this;
        }

        @Override
        public java.net.http.HttpClient build() {
            built = delegate.build();
            return built;
        }
    }
}
