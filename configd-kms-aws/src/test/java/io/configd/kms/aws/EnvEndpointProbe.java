package io.configd.kms.aws;

import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsUnavailableException;

import java.util.Map;

/**
 * Child-JVM half of {@link SdkEndpointParityTest}: environment variables cannot be set in-process, so the parent
 * launches this with the variable under test set and reads three lines back: where the real SDK's KMS and STS
 * clients send, and what the provider (built by its factory, with the production credential chain) does.
 */
public final class EnvEndpointProbe {

    private EnvEndpointProbe() {
    }

    public static void main(String[] args) {
        System.out.println("SDK_KMS=" + EndpointCapture.kms());
        System.out.println("SDK_STS=" + EndpointCapture.sts());
        try (KmsProvider p = new AwsKmsProviderFactory().create(new MapConfig(Map.of(
                        "configd.kms.aws.key.id", "alias/configd-root",
                        "configd.kms.aws.region", "eu-west-1",
                        "configd.kms.aws.timeout.ms", "3000")),
                new KmsBootContext("probe-node"))) {
            p.generateRootKey();
            System.out.println("PROVIDER=accepted");
        } catch (KmsUnavailableException e) {
            System.out.println("PROVIDER=" + e.getMessage().replace('\n', ' '));
        }
    }
}
