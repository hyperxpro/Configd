package io.configd.kms.aws;

import io.configd.common.kms.KmsUnavailableException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The per-connection TLS pin (AwsKmsClient.openConnection) sets the socket factory to
 * {@code SSLContext.getDefault().getSocketFactory()}. {@code SSLContext.setDefault} is the same JVM-wide weakening as
 * {@code HttpsURLConnection.setDefaultSSLSocketFactory}, which the pin exists to defeat, but the pin reads exactly
 * the value setDefault replaces. A co-resident library that installs a trust-all default context therefore makes the
 * provider send its SigV4-signed request (and, on Encrypt, the custody secret) to a server no trust anchor vouches for.
 */
class AwsKmsRedTeamTest {

    @Test
    void aJvmWideTrustAllDefaultSslContextIsNotUsedForKms(@TempDir Path dir) throws Exception {
        SSLContext original = SSLContext.getDefault();
        try (HttpsFixture untrusted = new HttpsFixture(dir, "untrusted", "ip:127.0.0.1")) {
            // Control: the fixture's self-signed certificate is in no trust store, so TLS fails before any request.
            assertThrows(KmsUnavailableException.class, () -> AwsKmsProviderContractTest.provider(untrusted.uri(),
                    AwsKmsProviderContractTest.ALIAS, "node-A", AwsKmsProviderContractTest.ACCESS_KEY_ID,
                    AwsKmsProviderContractTest.SECRET_KEY, Duration.ofSeconds(30)).generateRootKey());
            assertEquals(0, untrusted.requests(), "control: an untrusted certificate is refused");

            SSLContext trustAll = SSLContext.getInstance("TLS");
            trustAll.init(null, new TrustManager[] {new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, null);
            SSLContext.setDefault(trustAll);
            assertThrows(KmsUnavailableException.class, () -> AwsKmsProviderContractTest.provider(untrusted.uri(),
                    AwsKmsProviderContractTest.ALIAS, "node-A", AwsKmsProviderContractTest.ACCESS_KEY_ID,
                    AwsKmsProviderContractTest.SECRET_KEY, Duration.ofSeconds(30)).generateRootKey());
            assertEquals(0, untrusted.requests(), "with a JVM-wide trust-all SSLContext.setDefault the provider sent"
                    + " its signed KMS request (and the custody secret) to a server no trust anchor vouches for");
        } finally {
            SSLContext.setDefault(original);
        }
    }
}
