package io.configd.kms.aws;

import software.amazon.awssdk.core.SdkSystemSetting;
import software.amazon.awssdk.profiles.Profile;
import software.amazon.awssdk.profiles.ProfileFile;
import software.amazon.awssdk.profiles.ProfileFileSystemSetting;
import software.amazon.awssdk.profiles.ProfileProperty;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The endpoint an AWS SDK client would pick up from its surroundings when it is given no {@code endpointOverride},
 * resolved here so it can be validated like a configured endpoint and then handed to the SDK explicitly.
 *
 * <p>The SDK (2.59.11, {@code AwsClientEndpointProvider}) honours, in this order: the service system property
 * ({@code aws.endpointUrlKms}), the global one ({@code aws.endpointUrl}), the service environment variable
 * ({@code AWS_ENDPOINT_URL_KMS}), the global one ({@code AWS_ENDPOINT_URL}), the profile's {@code services} section
 * ({@code kms = endpoint_url = ...}), the profile property {@code kms.endpoint_url}, then the profile property
 * {@code endpoint_url}; none of them when {@code aws.ignoreConfiguredEndpointUrls} /
 * {@code AWS_IGNORE_CONFIGURED_ENDPOINT_URLS} / the profile's {@code ignore_configured_endpoint_urls} is true.
 * That class is {@code @SdkProtectedApi}, so its order is mirrored here rather than called, and pinned by tests
 * that compare this resolver with what a real SDK client sends to.
 *
 * <p>Without this, any of those could point the custody secret at a plain-http or attacker-chosen endpoint
 * that never passed {@code configd.kms.aws.endpoint}'s validation. There is no per-client switch to turn the
 * lookup off, and the global one would change every other SDK client in the JVM.
 */
final class AmbientEndpoint {

    enum Service {
        KMS("Kms", "KMS", "kms"),
        STS("Sts", "STS", "sts");

        final String systemProperty;
        final String environmentVariable;
        final String profileKey;

        Service(String camel, String upper, String profileKey) {
            this.systemProperty = "aws.endpointUrl" + camel;
            this.environmentVariable = "AWS_ENDPOINT_URL_" + upper;
            this.profileKey = profileKey;
        }
    }

    static final String GLOBAL_SYSTEM_PROPERTY = "aws.endpointUrl";
    static final String GLOBAL_ENVIRONMENT_VARIABLE = "AWS_ENDPOINT_URL";
    static final String IGNORE_SYSTEM_PROPERTY = "aws.ignoreConfiguredEndpointUrls";
    static final String IGNORE_ENVIRONMENT_VARIABLE = "AWS_IGNORE_CONFIGURED_ENDPOINT_URLS";
    static final String IGNORE_PROFILE_PROPERTY = "ignore_configured_endpoint_urls";
    private static final String ENDPOINT_URL = "endpoint_url";

    /** Where the SDK looks; the real process for production, a fixed map in tests. */
    interface Surroundings {
        String environmentVariable(String name);

        String systemProperty(String name);

        /** The shared config/credentials files, or {@code null} if there are none. */
        ProfileFile profileFile();

        String profileName();
    }

    /** An ambient endpoint value, and where it came from (for messages and the log; never the value itself). */
    record Found(String value, String origin) {
    }

    /** The endpoint a client will use: {@code uri} is {@code null} when the SDK's regional default applies. */
    record Effective(URI uri, String origin) {
    }

    private AmbientEndpoint() {
    }

    static Surroundings process() {
        return new Surroundings() {
            private ProfileFile profiles;

            @Override
            public String environmentVariable(String name) {
                return System.getenv(name);
            }

            @Override
            public String systemProperty(String name) {
                return System.getProperty(name);
            }

            @Override
            public ProfileFile profileFile() {
                if (profiles == null) {
                    profiles = ProfileFile.defaultProfileFile();
                }
                return profiles;
            }

            @Override
            public String profileName() {
                return ProfileFileSystemSetting.AWS_PROFILE.getStringValue().orElse("default");
            }
        };
    }

    static Optional<Found> resolve(Service svc, Surroundings env) {
        if (ignored(env)) {
            return Optional.empty();
        }
        return first(
                () -> property(env, svc.systemProperty),
                () -> property(env, GLOBAL_SYSTEM_PROPERTY),
                () -> variable(env, svc.environmentVariable),
                () -> variable(env, GLOBAL_ENVIRONMENT_VARIABLE),
                () -> servicesSection(env, svc),
                () -> profileProperty(env, svc.profileKey + "." + ENDPOINT_URL),
                () -> profileProperty(env, ENDPOINT_URL));
    }

    /**
     * The endpoint a client for {@code svc} will actually use: the configured one if set (it wins in the SDK
     * too), else an ambient one after the same validation, else {@code null} for the SDK's regional default.
     *
     * @throws AwsKmsException if an ambient endpoint applies and fails validation (fail closed)
     */
    static Effective effective(Service svc, AwsKmsConfig cfg, Surroundings env) {
        if (svc == Service.KMS && cfg.endpoint() != null) {
            return new Effective(cfg.endpoint(), AwsKmsConfig.PREFIX + AwsKmsConfig.ENDPOINT);
        }
        Optional<Found> found;
        try {
            found = resolve(svc, env);
        } catch (AwsKmsException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new AwsKmsException("could not read the AWS shared config files to check them for an "
                    + svc.profileKey + " endpoint override [" + e.getClass().getName() + "]");
        }
        if (found.isEmpty()) {
            return new Effective(null, "the SDK default endpoint for " + cfg.region());
        }
        String problem = AwsKmsConfig.endpointProblem(found.get().value().trim(), cfg.allowInsecureHttp());
        if (problem != null) {
            throw new AwsKmsException("the " + svc.profileKey + " endpoint from " + found.get().origin() + " "
                    + problem + " (the SDK would use it because " + (svc == Service.KMS
                    ? AwsKmsConfig.PREFIX + AwsKmsConfig.ENDPOINT + " is unset" : "nothing overrides it") + ")");
        }
        URI uri = URI.create(found.get().value().trim());
        AwsKmsConfig.warnIfInsecure(uri, found.get().origin());
        return new Effective(uri, found.get().origin());
    }

    private static boolean ignored(Surroundings env) {
        String v = env.systemProperty(IGNORE_SYSTEM_PROPERTY);
        String origin = "system property " + IGNORE_SYSTEM_PROPERTY;
        if (v == null) {
            v = env.environmentVariable(IGNORE_ENVIRONMENT_VARIABLE);
            origin = "environment variable " + IGNORE_ENVIRONMENT_VARIABLE;
        }
        if (v != null) {
            // The SDK rejects a non-boolean here too; failing closed beats guessing which way it went.
            String t = v.trim().toLowerCase(Locale.ROOT);
            if (t.equals("true") || t.equals("false")) {
                return t.equals("true");
            }
            throw new AwsKmsException(origin + " must be true or false");
        }
        return profile(env).flatMap(p -> p.booleanProperty(IGNORE_PROFILE_PROPERTY)).orElse(false);
    }

    /**
     * The container-credentials or instance-metadata endpoint the SDK's credential chain would fetch over https, if
     * either does: {@code aws.containerCredentialsFullUri} / {@code AWS_CONTAINER_CREDENTIALS_FULL_URI}, and
     * {@code aws.ec2MetadataServiceEndpoint} / {@code AWS_EC2_METADATA_SERVICE_ENDPOINT} / the profile's
     * {@code ec2_metadata_service_endpoint}, each in the SDK's order. The SDK fetches them on its own
     * {@code HttpURLConnection}, which takes the JVM-wide default TLS socket factory and hostname verifier
     * ({@code HttpsURLConnection.setDefaultSSLSocketFactory}, {@code setDefaultHostnameVerifier},
     * {@code SSLContext.setDefault}); the SDK offers no way to hand it the provider's pinned trust, and a replaced
     * default socket factory cannot be detected (the JDK returns a fresh factory object on every call).
     */
    static Optional<Found> credentialEndpointOverTls(Surroundings env) {
        SdkSystemSetting container = SdkSystemSetting.AWS_CONTAINER_CREDENTIALS_FULL_URI;
        SdkSystemSetting imds = SdkSystemSetting.AWS_EC2_METADATA_SERVICE_ENDPOINT;
        List<Optional<Found>> effective = List.of(
                first(() -> property(env, container.property()),
                        () -> variable(env, container.environmentVariable())),
                first(() -> property(env, imds.property()),
                        () -> variable(env, imds.environmentVariable()),
                        () -> profileProperty(env, ProfileProperty.EC2_METADATA_SERVICE_ENDPOINT)));
        for (Optional<Found> f : effective) {
            if (f.isPresent() && f.get().value().trim().toLowerCase(Locale.ROOT).startsWith("https:")) {
                return f;
            }
        }
        return Optional.empty();
    }

    private static Optional<Found> property(Surroundings env, String name) {
        return Optional.ofNullable(env.systemProperty(name)).map(v -> new Found(v, "system property " + name));
    }

    private static Optional<Found> variable(Surroundings env, String name) {
        return Optional.ofNullable(env.environmentVariable(name))
                .map(v -> new Found(v, "environment variable " + name));
    }

    private static Optional<Found> servicesSection(Surroundings env, Service svc) {
        ProfileFile file = env.profileFile();
        return profile(env).flatMap(p -> p.property("services"))
                .flatMap(name -> file.getSection("services", name)
                        .flatMap(section -> section.property(svc.profileKey + "." + ENDPOINT_URL))
                        .map(v -> new Found(v, "the [services " + name + "] section of the AWS config file")));
    }

    private static Optional<Found> profileProperty(Surroundings env, String property) {
        return profile(env).flatMap(p -> p.property(property))
                .map(v -> new Found(v, "the profile property " + property + " in the AWS config file"));
    }

    private static Optional<Profile> profile(Surroundings env) {
        ProfileFile file = env.profileFile();
        return file == null ? Optional.empty() : file.profile(env.profileName());
    }

    @SafeVarargs
    private static Optional<Found> first(Supplier<Optional<Found>>... candidates) {
        for (Supplier<Optional<Found>> c : candidates) {
            Optional<Found> f = c.get();
            if (f.isPresent()) {
                return f;
            }
        }
        return Optional.empty();
    }
}
