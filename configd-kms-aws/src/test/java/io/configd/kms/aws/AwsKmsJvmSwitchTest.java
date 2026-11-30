package io.configd.kms.aws;

import io.configd.common.config.ConfigException;
import io.configd.common.kms.JdkHttpClientSwitches;
import io.configd.common.kms.KmsBootContext;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JVM-wide JDK switches that print what an AWS KMS request carries (the SigV4 signature, an STS session token, the
 * custody secret), and the credential endpoints the SDK fetches outside the provider's pinned TLS. All against fixed
 * sources: no real switch is set, and no credential endpoint is ever contacted.
 */
class AwsKmsJvmSwitchTest {

    private static final KmsBootContext CTX = new KmsBootContext("node-A");
    private static final String KEY_ARN = "arn:aws:kms:eu-west-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";

    private static Map<String, String> cfg(String endpoint) {
        Map<String, String> m = new HashMap<>(Map.of("configd.kms.aws.key.id", KEY_ARN));
        if (endpoint != null) {
            m.put("configd.kms.aws.endpoint", endpoint);
        }
        return m;
    }

    private static JdkHttpClientSwitches.Sources launchedWith(String... args) {
        return new JdkHttpClientSwitches.Sources() {
            @Override
            public String liveProperty(String name) {
                return null;
            }

            @Override
            public List<String> launchArguments() {
                return List.of(args);
            }

            @Override
            public String netProperty(String name) {
                return null;
            }
        };
    }

    @Test
    void aTlsPlaintextDumpOrAnHttpUrlConnectionCaptureRefusesTheProviderUnlessTheEndpointIsLoopback() {
        for (String arg : List.of("-Djavax.net.debug=all", "-Djavax.net.debug=ssl:record:plaintext",
                "-Djavax.net.debug", "-Dsun.net.http.captureRules=/etc/configd/capture-rules")) {
            for (String endpoint : new String[]{null, "https://kms.eu-west-1.amazonaws.com"}) {
                String msg = assertThrows(ConfigException.class,
                        () -> AwsKmsConfig.parse(new MapConfig(cfg(endpoint)), CTX, launchedWith(arg)),
                        arg + " with endpoint " + endpoint).getMessage();
                assertTrue(msg.contains("session token") && msg.contains("custody secret"), msg);
            }
            AwsKmsConfig.parse(new MapConfig(cfg("http://127.0.0.1:4566")), CTX, launchedWith(arg));
        }
        // Controls: no switch, and TLS debugging that dumps no plaintext.
        AwsKmsConfig.parse(new MapConfig(cfg(null)), CTX, launchedWith());
        AwsKmsConfig.parse(new MapConfig(cfg(null)), CTX, launchedWith("-Djavax.net.debug=ssl:handshake"));
        // The java.net.http switches do not reach HttpURLConnection, so they are not this provider's concern.
        AwsKmsConfig.parse(new MapConfig(cfg(null)), CTX, launchedWith("-Djdk.httpclient.HttpClient.log=headers"));
    }

    @Test
    void anHttpsCredentialEndpointIsRefusedBecauseTheSdkFetchesItOutsideThePinnedTls() {
        AwsKmsConfig config = AwsKmsConfig.parse(new MapConfig(cfg(null)), CTX, launchedWith());
        try (SdkHttpClient http = UrlConnectionHttpClient.create()) {
            List<AmbientEndpoint.Surroundings> refused = List.of(
                    AmbientEndpointTest.surroundings(Map.of("AWS_CONTAINER_CREDENTIALS_FULL_URI",
                            "https://credentials.example/creds"), Map.of(), null),
                    AmbientEndpointTest.surroundings(Map.of(), Map.of("aws.containerCredentialsFullUri",
                            "HTTPS://credentials.example/creds"), null),
                    AmbientEndpointTest.surroundings(Map.of("AWS_EC2_METADATA_SERVICE_ENDPOINT",
                            "https://imds.example"), Map.of(), null),
                    AmbientEndpointTest.surroundings(Map.of(), Map.of(), """
                            [default]
                            ec2_metadata_service_endpoint = https://imds.example
                            """));
            for (AmbientEndpoint.Surroundings env : refused) {
                String msg = assertThrows(AwsKmsException.class,
                        () -> AwsCredentialsChain.create(http, config, env)).getMessage();
                assertTrue(msg.contains("is https") && !msg.contains("credentials.example")
                        && !msg.contains("imds.example"), "names the source, never the value: " + msg);
            }
            // The SDK's precedence: a system property beats the environment, so the https variable is never used.
            AwsCredentialsChain.create(http, config, AmbientEndpointTest.surroundings(
                    Map.of("AWS_CONTAINER_CREDENTIALS_FULL_URI", "https://credentials.example/creds"),
                    Map.of("aws.containerCredentialsFullUri", "http://169.254.170.23/v1/credentials"), null)).close();
            // Plain http to the link-local endpoints ECS and EKS provide: nothing for a TLS default to weaken.
            AwsCredentialsChain.create(http, config, AmbientEndpointTest.surroundings(Map.of(
                    "AWS_CONTAINER_CREDENTIALS_FULL_URI", "http://169.254.170.23/v1/credentials",
                    "AWS_EC2_METADATA_SERVICE_ENDPOINT", "http://169.254.169.254"), Map.of(), null)).close();
        }
    }
}
