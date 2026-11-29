package io.configd.kms.aws;

import io.configd.common.kms.KmsProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.function.Function;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the SHIPPED artifact works: the shaded jar is loaded with nothing but {@code configd-common} beside it, in
 * a class loader whose parent is the platform loader (so the unshaded SDK on this test's classpath is invisible),
 * exactly as the runtime image's flat {@code /app/libs} classpath sees it. The provider must be found by
 * {@link ServiceLoader} and complete a real round-trip against the in-process fake, through the default
 * credential chain: once with system-property credentials, once through IRSA web identity (an STS exchange).
 *
 * <p>Runs in the {@code integration-test} phase (the {@code shaded-jar} surefire execution), after the jar exists.
 */
@Tag("shaded-jar")
class AwsKmsShadedJarTest {

    private static final String REGION = "eu-west-1";
    private static final String ALIAS = "alias/configd-root";
    private static final List<String> PROPS = List.of("aws.accessKeyId", "aws.secretAccessKey", "aws.sessionToken",
            "aws.webIdentityTokenFile", "aws.roleArn", "aws.roleSessionName", "aws.endpointUrlSts", "aws.region");

    private final Map<String, String> savedProps = new HashMap<>();
    private FakeAwsKms kms;

    @BeforeEach
    void start() throws IOException {
        PROPS.forEach(k -> savedProps.put(k, System.getProperty(k)));
        PROPS.forEach(System::clearProperty);
        kms = new FakeAwsKms(REGION);
        kms.alias(ALIAS, kms.createKey());
    }

    @AfterEach
    void stop() {
        kms.close();
        savedProps.forEach((k, v) -> {
            if (v == null) {
                System.clearProperty(k);
            } else {
                System.setProperty(k, v);
            }
        });
    }

    static Path shadedJar() {
        String p = System.getProperty("configd.kms.aws.shadedJar");
        assertNotNull(p, "configd.kms.aws.shadedJar is not set: this test runs in the shaded-jar surefire execution");
        Path jar = Path.of(p);
        assertTrue(Files.isRegularFile(jar), "the shaded jar " + jar + " does not exist: run the package phase first");
        return jar;
    }

    private static URLClassLoader isolatedLoader() throws IOException {
        URL common = KmsProvider.class.getProtectionDomain().getCodeSource().getLocation();
        return new URLClassLoader("shaded-aws-kms", new URL[]{shadedJar().toUri().toURL(), common},
                ClassLoader.getPlatformClassLoader());
    }

    @Test
    void serviceLoaderFindsTheProviderAndRoundTripsUsingOnlyTheShadedJar() throws Exception {
        kms.credentials("TESTSHADEDJAR0000001", "shaded-jar-secret-access-key-000000000001");
        System.setProperty("aws.accessKeyId", "TESTSHADEDJAR0000001");
        System.setProperty("aws.secretAccessKey", "shaded-jar-secret-access-key-000000000001");
        try (URLClassLoader loader = isolatedLoader()) {
            roundTrip(loader);
            Class<?> sdk = Class.forName("software.amazon.awssdk.services.kms.KmsClient", false, loader);
            assertSame(loader, sdk.getClassLoader(), "the SDK came from the shaded jar, not the test classpath");
        }
        assertEquals(1, kms.calls("Encrypt"));
        assertEquals(1, kms.calls("Decrypt"));
    }

    @Test
    void irsaWebIdentityCredentialsWorkFromTheShadedJar(@TempDir Path dir) throws Exception {
        String role = "arn:aws:iam::111122223333:role/configd";
        String token = "eyJhbGciOiJSUzI1NiJ9.projected-service-account-token.sig";
        Path tokenFile = dir.resolve("token");
        Files.writeString(tokenFile, token);
        kms.webIdentityToken(role, token);
        System.setProperty("aws.webIdentityTokenFile", tokenFile.toString());
        System.setProperty("aws.roleArn", role);
        System.setProperty("aws.roleSessionName", "configd-node");
        System.setProperty("aws.endpointUrlSts", kms.endpoint().toString());
        try (URLClassLoader loader = isolatedLoader()) {
            roundTrip(loader);
        }
        assertEquals(2, kms.calls("sts:AssumeRoleWithWebIdentity"), "one STS exchange per provider operation");
        assertEquals(1, kms.calls("Decrypt"), "KMS accepted the session credentials STS issued");
    }

    @Test
    void shadedJarIsSelfContainedWithoutNettyOrApacheAndKeepsEveryServiceFile() throws IOException {
        Path jar = shadedJar();
        try (JarFile jf = new JarFile(jar.toFile())) {
            List<String> names = jf.stream().map(JarEntry::getName).toList();
            for (String banned : List.of("io/netty/", "org/apache/http/", "org/apache/hc/", "io/configd/common/",
                    "org/agrona/", "org/slf4j/", "software/amazon/awssdk/http/apache", "software/amazon/awssdk/http/nio")) {
                assertFalse(names.stream().anyMatch(n -> n.startsWith(banned)), "the shaded jar must not carry "
                        + banned);
            }
            for (String required : List.of("io/configd/kms/aws/AwsKmsProviderFactory.class",
                    "software/amazon/awssdk/services/kms/KmsClient.class",
                    "software/amazon/awssdk/services/sts/auth/StsWebIdentityTokenFileCredentialsProvider.class",
                    "software/amazon/awssdk/http/urlconnection/UrlConnectionHttpClient.class",
                    "io/configd/kms/aws/shaded/org/slf4j/LoggerFactory.class",
                    "io/configd/kms/aws/shaded/org/slf4j/impl/StaticLoggerBinder.class")) {
                assertTrue(names.contains(required), "the shaded jar must carry " + required);
            }
            assertEquals(Set.of("io.configd.kms.aws.AwsKmsProviderFactory"),
                    serviceLines(jf, "io.configd.common.kms.KmsProviderFactory"));
            assertEquals(Set.of("software.amazon.awssdk.services.kms.internal.warmup.KmsWarmUpProvider",
                            "software.amazon.awssdk.services.sts.internal.warmup.StsWarmUpProvider"),
                    serviceLines(jf, "software.amazon.awssdk.core.warmup.SdkWarmUpProvider"),
                    "kms and sts both register a warm-up provider; the merge must keep both");
            assertEquals(Set.of("software.amazon.awssdk.http.urlconnection.UrlConnectionSdkHttpService"),
                    serviceLines(jf, "software.amazon.awssdk.http.SdkHttpService"));
            assertFalse(serviceLines(jf, "software.amazon.awssdk.thirdparty.jackson.core.JsonFactory").isEmpty());
        }
    }

    private static Set<String> serviceLines(JarFile jf, String service) throws IOException {
        JarEntry e = jf.getJarEntry("META-INF/services/" + service);
        assertNotNull(e, "META-INF/services/" + service + " must survive shading");
        return new String(jf.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8).lines()
                .map(String::trim).filter(l -> !l.isEmpty() && !l.startsWith("#")).collect(Collectors.toSet());
    }

    /** Everything through the isolated loader's own copies of the SPI types, by reflection. */
    private void roundTrip(ClassLoader loader) throws Exception {
        Class<?> factoryType = Class.forName("io.configd.common.kms.KmsProviderFactory", true, loader);
        Class<?> configType = Class.forName("io.configd.common.config.ConfigSource", true, loader);
        Class<?> ctxType = Class.forName("io.configd.common.kms.KmsBootContext", true, loader);
        Class<?> providerType = Class.forName("io.configd.common.kms.KmsProvider", true, loader);
        Class<?> wrappedType = Class.forName("io.configd.common.kms.WrappedKey", true, loader);
        assertSame(loader, factoryType.getClassLoader(), "the SPI must come from the isolated copy of configd-common");

        List<Object> factories = new ArrayList<>();
        for (Iterator<?> it = ServiceLoader.load(factoryType, loader).iterator(); it.hasNext(); ) {
            factories.add(it.next());
        }
        Object factory = null;
        for (Object f : factories) {
            if ("aws-kms".equals(factoryType.getMethod("type").invoke(f))) {
                factory = f;
            }
        }
        assertNotNull(factory, "ServiceLoader must discover aws-kms from the shaded jar, found " + factories);
        assertSame(loader, factory.getClass().getClassLoader());

        Map<String, String> settings = Map.of(
                "configd.kms.aws.key.id", ALIAS,
                "configd.kms.aws.region", REGION,
                "configd.kms.aws.endpoint", kms.endpoint().toString(),
                "configd.kms.aws.timeout.ms", "60000");
        Object cfg = configSource(configType, settings);
        Object ctx = ctxType.getConstructor(String.class).newInstance("node-shaded");
        Method create = factoryType.getMethod("create", configType, ctxType);

        Object provisioned;
        try (AutoCloseable p = (AutoCloseable) create.invoke(factory, cfg, ctx)) {
            provisioned = providerType.getMethod("generateRootKey").invoke(p);
        }
        Object root = provisioned.getClass().getMethod("rootKey").invoke(provisioned);
        Object wrapped = provisioned.getClass().getMethod("wrapped").invoke(provisioned);
        Object unwrapped;
        try (AutoCloseable p = (AutoCloseable) create.invoke(factory, cfg, ctx)) {
            unwrapped = providerType.getMethod("unwrap", wrappedType).invoke(p, wrapped);
        }
        assertArrayEquals(material(root), material(unwrapped), "a fresh provider unwraps to the identical secret");
        assertEquals(32, material(root).length);
    }

    private static byte[] material(Object rootKey) throws Exception {
        Function<byte[], byte[]> copy = byte[]::clone;
        return (byte[]) rootKey.getClass().getMethod("withMaterial", Function.class).invoke(rootKey, copy);
    }

    private static Object configSource(Class<?> configType, Map<String, String> settings) {
        InvocationHandler h = (proxy, method, args) -> switch (method.getName()) {
            case "getString" -> Optional.ofNullable(settings.get((String) args[0]));
            case "keysWithPrefix" -> settings.keySet().stream().filter(k -> k.startsWith((String) args[0]))
                    .collect(Collectors.toSet());
            case "toString" -> "ShadedJarTestConfig";
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> InvocationHandler.invokeDefault(proxy, method, args);
        };
        return Proxy.newProxyInstance(configType.getClassLoader(), new Class<?>[]{configType}, h);
    }
}
