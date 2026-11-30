package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KeyId;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.WrappedKey;

import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.EncryptionAlgorithmSpec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/**
 * Child-JVM half of {@link AwsKmsSdkLoggingFreshJvmTest}: a fresh JVM, launched with a
 * {@code java.util.logging.config.file}, so the SDK's loggers are created only as the first operation runs, the way
 * they are on a server's first boot. {@code <mode> <endpoint> <keyArn> <accessKeyId> <secretKey> <sessionToken>}:
 * mode {@code sdk} sends one Encrypt from a bare SDK client (the control), mode {@code provider} provisions and
 * unseals once through the provider. Prints {@code DONE} on success.
 */
public final class SdkLoggingProbe {

    private SdkLoggingProbe() {
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        URI endpoint = URI.create(args[1]);
        String keyArn = args[2];
        AwsSessionCredentials creds = AwsSessionCredentials.create(args[3], args[4], args[5]);
        if (mode.equals("sdk")) {
            try (KmsClient raw = KmsClient.builder()
                    .region(Region.of(AwsKmsProviderContractTest.REGION))
                    .endpointOverride(endpoint)
                    .credentialsProvider(StaticCredentialsProvider.create(creds))
                    .httpClient(UrlConnectionHttpClient.create(SdkLoggingProbe::directConnection))
                    .build()) {
                raw.encrypt(b -> b.keyId(keyArn).plaintext(SdkBytes.fromByteArray(new byte[32]))
                        .encryptionContext(Map.of(AwsKmsProvider.CONTEXT_KEY, "control"))
                        .encryptionAlgorithm(EncryptionAlgorithmSpec.SYMMETRIC_DEFAULT));
            }
        } else if (mode.equals("unseal")) {
            // An existing node's boot: the JVM's first and only provider operation is the unseal of its carrier.
            AwsKmsConfig cfg = AwsKmsConfig.parse(new MapConfig(Map.of(
                            "configd.kms.aws.key.id", keyArn,
                            "configd.kms.aws.region", AwsKmsProviderContractTest.REGION,
                            "configd.kms.aws.endpoint", endpoint.toString(),
                            "configd.kms.aws.timeout.ms", "120000")),
                    new KmsBootContext("probe-node"));
            WrappedKey carrier = new WrappedKey(new KeyId(AwsKmsProvider.TYPE, args[6], 1),
                    Base64.getDecoder().decode(args[7]), Map.of());
            try (KmsProvider p = new AwsKmsProvider(cfg, http -> StaticCredentialsProvider.create(creds),
                    new SecureRandom())) {
                System.err.println("PROBE-OP 1 unwrap (boot)");
                p.unwrap(carrier).close();
                System.err.println("PROBE-OP end");
            }
        } else {
            AwsKmsConfig cfg = AwsKmsConfig.parse(new MapConfig(Map.of(
                            "configd.kms.aws.key.id", keyArn,
                            "configd.kms.aws.region", AwsKmsProviderContractTest.REGION,
                            "configd.kms.aws.endpoint", endpoint.toString(),
                            "configd.kms.aws.timeout.ms", "120000")),
                    new KmsBootContext("probe-node"));
            try (KmsProvider p = new AwsKmsProvider(cfg, http -> StaticCredentialsProvider.create(creds),
                    new SecureRandom())) {
                // Markers on stderr, the console handler's stream, so the parent can tell which operation leaked.
                System.err.println("PROBE-OP 1 generateRootKey");
                KmsProvider.Provisioned prov = p.generateRootKey();
                System.err.println("PROBE-OP 2 unwrap");
                p.unwrap(prov.wrapped()).close();
                System.err.println("PROBE-OP end");
            }
        }
        System.out.println("DONE");
    }

    /** A bare SDK client's connection: no proxy, JVM-default TLS, nothing of the provider's. */
    static HttpURLConnection directConnection(URI uri) {
        try {
            return (HttpURLConnection) uri.toURL().openConnection(Proxy.NO_PROXY);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
