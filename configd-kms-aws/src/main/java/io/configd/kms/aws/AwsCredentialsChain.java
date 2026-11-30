package io.configd.kms.aws;

import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProviderChain;
import software.amazon.awssdk.auth.credentials.ContainerCredentialsProvider;
import software.amazon.awssdk.auth.credentials.EnvironmentVariableCredentialsProvider;
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.ProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.SystemPropertyCredentialsProvider;
import software.amazon.awssdk.core.SdkSystemSetting;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.StsClientBuilder;
import software.amazon.awssdk.services.sts.auth.StsWebIdentityTokenFileCredentialsProvider;
import software.amazon.awssdk.utils.SdkAutoCloseable;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The SDK default credential chain, in the SDK's own order (system properties, environment, web identity / IRSA,
 * profile, container, instance metadata), with one difference: the web-identity step's STS client is built here
 * on the operation's HTTP client. {@code DefaultCredentialsProvider} would build its own STS client on a default
 * HTTP client, which honours JVM and environment proxy settings and is not aborted at the operation deadline.
 * The container and instance-metadata steps already connect without a proxy.
 */
final class AwsCredentialsChain implements AwsCredentialsProvider, SdkAutoCloseable {

    private static final Logger LOG = Logger.getLogger(AwsCredentialsChain.class.getName());

    private final AwsCredentialsProviderChain chain;
    private final StsClient sts;

    private AwsCredentialsChain(AwsCredentialsProviderChain chain, StsClient sts) {
        this.chain = chain;
        this.sts = sts;
    }

    static AwsCredentialsChain create(SdkHttpClient http, AwsKmsConfig cfg) {
        return create(http, cfg, AmbientEndpoint.process());
    }

    static AwsCredentialsChain create(SdkHttpClient http, AwsKmsConfig cfg, AmbientEndpoint.Surroundings env) {
        // The container and instance-metadata steps connect on the SDK's own HttpURLConnection, outside the
        // provider's pinned TLS: over plain http to their link-local or loopback addresses that pins nothing anyway,
        // but over https it would trust whatever the JVM-wide defaults say.
        AmbientEndpoint.credentialEndpointOverTls(env).ifPresent(f -> {
            throw new AwsKmsException("the AWS credential endpoint from " + f.origin() + " is https: the SDK fetches"
                    + " it on its own HttpURLConnection with the JVM-wide default TLS socket factory and hostname"
                    + " verifier, which any code in the JVM can replace with trust-all ones and this provider cannot pin."
                    + " Refusing to send credentials-endpoint tokens over it; use the plain-http link-local endpoint"
                    + " ECS or EKS provides, or another credential source");
        });
        List<AwsCredentialsProvider> providers = new ArrayList<>();
        providers.add(SystemPropertyCredentialsProvider.create());
        providers.add(EnvironmentVariableCredentialsProvider.create());
        StsClient sts = null;
        // Built only when IRSA is configured: an STS client costs seconds of initialisation in a cold JVM.
        if (SdkSystemSetting.AWS_WEB_IDENTITY_TOKEN_FILE.getStringValue().isPresent()) {
            // The STS call carries the web-identity token: its endpoint gets the same checks as the KMS one.
            AmbientEndpoint.Effective endpoint =
                    AmbientEndpoint.effective(AmbientEndpoint.Service.STS, cfg, AmbientEndpoint.process());
            StsClientBuilder b = StsClient.builder()
                    .region(Region.of(cfg.region()))
                    .httpClient(http)
                    .overrideConfiguration(o -> o.apiCallTimeout(cfg.timeout())
                            .apiCallAttemptTimeout(cfg.attemptTimeout())
                            .retryStrategy(RetryMode.STANDARD));
            if (endpoint.uri() != null) {
                b.endpointOverride(endpoint.uri());
            }
            LOG.log(Level.INFO, "AWS KMS provider: STS (web identity) endpoint "
                    + (endpoint.uri() == null ? "is " + endpoint.origin()
                    : AwsKmsConfig.origin(endpoint.uri()) + " (from " + endpoint.origin() + ")"));
            sts = b.build();
            providers.add(StsWebIdentityTokenFileCredentialsProvider.builder()
                    .stsClient(sts)
                    .asyncCredentialUpdateEnabled(false)
                    .build());
        }
        providers.add(ProfileCredentialsProvider.create());
        providers.add(ContainerCredentialsProvider.builder().build());
        providers.add(InstanceProfileCredentialsProvider.builder().build());
        return new AwsCredentialsChain(AwsCredentialsProviderChain.builder()
                .credentialsProviders(providers)
                .reuseLastProviderEnabled(false)
                .build(), sts);
    }

    @Override
    public AwsCredentials resolveCredentials() {
        return chain.resolveCredentials();
    }

    @Override
    public void close() {
        chain.close();
        if (sts != null) {
            sts.close();
        }
    }

    @Override
    public String toString() {
        return "AwsCredentialsChain[sysprops, env, " + (sts == null ? "" : "web-identity, ")
                + "profile, container, imds]";
    }
}
