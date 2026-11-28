package io.configd.kms.aws;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.HttpExecuteResponse;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sts.StsClient;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Asks the REAL SDK where it would send a request when given no {@code endpointOverride}: a client is built
 * exactly as an unconfigured one would be, on an in-memory HTTP client that records the request URI and answers
 * from a canned body. No socket is opened. This is the ground truth the {@link AmbientEndpoint} resolver is
 * compared against.
 */
final class EndpointCapture {

    private EndpointCapture() {
    }

    /** {@code scheme://host[:port]} the SDK's KMS client targets in the current process surroundings. */
    static String kms() {
        Recorder rec = new Recorder("{\"KeyId\":\"arn:aws:kms:eu-west-1:111122223333:key/"
                + "1234abcd-12ab-34cd-56ef-1234567890ab\",\"CiphertextBlob\":\"AAAA\"}");
        try (KmsClient c = KmsClient.builder().region(Region.EU_WEST_1).httpClient(rec)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIACAPTURE", "s")))
                .build()) {
            c.encrypt(b -> b.keyId("alias/x").plaintext(SdkBytes.fromByteArray(new byte[32])));
        }
        return origin(rec.seen.get());
    }

    /** The same for the SDK's STS client. */
    static String sts() {
        Recorder rec = new Recorder("<GetCallerIdentityResponse/>");
        try (StsClient c = StsClient.builder().region(Region.EU_WEST_1).httpClient(rec)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("AKIACAPTURE", "s")))
                .build()) {
            c.getCallerIdentity();
        } catch (RuntimeException ignored) {
            // the canned body need not unmarshal: the request URI is already recorded
        }
        return origin(rec.seen.get());
    }

    static String origin(URI u) {
        return u.getScheme() + "://" + u.getHost() + (u.getPort() < 0 ? "" : ":" + u.getPort());
    }

    private static final class Recorder implements SdkHttpClient {
        private final byte[] body;
        private final AtomicReference<URI> seen = new AtomicReference<>();

        Recorder(String body) {
            this.body = body.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
            seen.compareAndSet(null, request.httpRequest().getUri());
            return new ExecutableHttpRequest() {
                @Override
                public HttpExecuteResponse call() {
                    return HttpExecuteResponse.builder()
                            .response(SdkHttpResponse.builder().statusCode(200)
                                    .putHeader("Content-Type", "application/x-amz-json-1.1").build())
                            .responseBody(AbortableInputStream.create(new ByteArrayInputStream(body)))
                            .build();
                }

                @Override
                public void abort() {
                }
            };
        }

        @Override
        public String clientName() {
            return "endpoint-capture";
        }

        @Override
        public void close() {
        }
    }
}
