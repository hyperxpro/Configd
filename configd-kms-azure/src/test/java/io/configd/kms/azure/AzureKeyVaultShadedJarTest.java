package io.configd.kms.azure;

import io.configd.common.kms.KmsProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeSet;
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
 * Proves the SHIPPED artifact works, and works beside the AWS one: the Azure shaded jar, the AWS shaded jar and
 * {@code configd-common} are loaded together into one class loader whose parent is the platform loader (so the
 * unshaded SDKs on this test's classpath are invisible), as the runtime image's flat {@code /app/libs/*} classpath
 * sees them. {@link ServiceLoader} must find both providers, and the Azure one must round-trip through the
 * production credential chain (workload identity) against the in-process fakes, then against Lowkey Vault when
 * containers are enabled.
 *
 * <p>Runs in the {@code integration-test} phase (the {@code shaded-jar} surefire execution), after the jar exists.
 */
@Tag("shaded-jar")
class AzureKeyVaultShadedJarTest {

    private static final String SHADED = "io/configd/kms/azure/shaded/";
    private static final String KEY = "configd-root";
    private static final String TENANT = FakeKeyVault.TENANT;
    private static final String CLIENT = "66666666-7777-8888-9999-000000000000";
    private static final List<String> PROPS = List.of("AZURE_FEDERATED_TOKEN_FILE", "AZURE_TENANT_ID",
            "AZURE_CLIENT_ID", "AZURE_AUTHORITY_HOST");

    private final Map<String, String> savedProps = new HashMap<>();

    @BeforeEach
    void saveProps() {
        PROPS.forEach(k -> savedProps.put(k, System.getProperty(k)));
    }

    @AfterEach
    void restoreProps() {
        savedProps.forEach((k, v) -> {
            if (v == null) {
                System.clearProperty(k);
            } else {
                System.setProperty(k, v);
            }
        });
    }

    static Path jar(String property) {
        String p = System.getProperty(property);
        assertNotNull(p, property + " is not set: this test runs in the shaded-jar surefire execution");
        Path jar = Path.of(p);
        assertTrue(Files.isRegularFile(jar), "the shaded jar " + jar + " does not exist: run the package phase first");
        return jar;
    }

    private static URLClassLoader bothProviders() throws IOException {
        URL common = KmsProvider.class.getProtectionDomain().getCodeSource().getLocation();
        return new URLClassLoader("app-libs", new URL[]{jar("configd.kms.azure.shadedJar").toUri().toURL(),
                jar("configd.kms.aws.shadedJar").toUri().toURL(), common}, ClassLoader.getPlatformClassLoader());
    }

    @Test
    void bothShadedJarsLoadTogetherAndAzureRoundTripsThroughWorkloadIdentity(@TempDir Path dir) throws Exception {
        String assertion = FakeEntra.fakeJwt("system:serviceaccount:configd:configd-node");
        String issued = "shaded-jar-entra-bearer-0001";
        Path tokenFile = dir.resolve("token");
        Files.writeString(tokenFile, assertion);
        try (FakeKeyVault kv = new FakeKeyVault(); FakeEntra entra = new FakeEntra(TENANT, CLIENT, assertion, issued)) {
            kv.createKey(KEY);
            kv.accept(issued);
            System.setProperty("AZURE_FEDERATED_TOKEN_FILE", tokenFile.toString());
            System.setProperty("AZURE_TENANT_ID", TENANT);
            System.setProperty("AZURE_CLIENT_ID", CLIENT);
            System.setProperty("AZURE_AUTHORITY_HOST", entra.authorityHost().toString());
            Map<String, String> settings = Providers.settings(kv, KEY, "node-shaded",
                    java.time.Duration.ofSeconds(60));
            settings.put(AzureKeyVaultConfig.PREFIX + "identity.instance.discovery", "false");
            try (URLClassLoader loader = bothProviders()) {
                Map<String, Object> factories = factories(loader);
                assertEquals(Set.of("aws-kms", "azure-key-vault"), factories.keySet(),
                        "ServiceLoader must discover both providers from the shared classpath");
                roundTrip(loader, factories.get("azure-key-vault"), settings);
                linkAws(loader, factories.get("aws-kms"));
                Class<?> sdk = Class.forName(
                        "io.configd.kms.azure.shaded.com.azure.security.keyvault.keys.cryptography.CryptographyClient",
                        false, loader);
                assertSame(loader, sdk.getClassLoader(), "the SDK came from the shaded jar, not the test classpath");
            }
            assertEquals(2, entra.issued(), "the production chain's workload-identity step ran in the shaded jar");
            assertEquals(1, kv.calls("unwrapKey"));
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "configd.it.containers", matches = "true")
    void theShadedJarRoundTripsAgainstLowkeyVaultBesideTheAwsJar(@TempDir Path dir) throws Exception {
        try (LowkeyVaultFixture lowkey = LowkeyVaultFixture.start(dir)) {
            String key = lowkey.createKey("configd-shaded");
            Map<String, String> settings = Providers.settings(key, "node-shaded", java.time.Duration.ofSeconds(60),
                    lowkey.caPem());
            settings.put(AzureKeyVaultConfig.PREFIX + "key.versions", lowkey.versions("configd-shaded"));
            System.setProperty("AZURE_FEDERATED_TOKEN_FILE", lowkey.writeAssertion(dir).toString());
            System.setProperty("AZURE_TENANT_ID", LowkeyVaultFixture.TENANT);
            System.setProperty("AZURE_CLIENT_ID", LowkeyVaultFixture.CLIENT);
            System.setProperty("AZURE_AUTHORITY_HOST", lowkey.entraAuthorityHost().toString());
            settings.put(AzureKeyVaultConfig.PREFIX + "identity.instance.discovery", "false");
            try (URLClassLoader loader = bothProviders()) {
                roundTrip(loader, factories(loader).get("azure-key-vault"), settings);
            }
        }
    }

    @Test
    void shadedJarIsSelfContainedFullyRelocatedAndClashesWithNothingInTheAwsJar() throws IOException {
        Set<String> azure = entries(jar("configd.kms.azure.shadedJar"));
        Set<String> aws = entries(jar("configd.kms.aws.shadedJar"));
        Set<String> unrelocated = new TreeSet<>();
        for (String n : azure) {
            if (n.endsWith(".class") && !n.startsWith("io/configd/kms/azure/")) {
                unrelocated.add(n);
            }
        }
        assertEquals(Set.of(), unrelocated, "every third-party class is relocated under " + SHADED);
        Set<String> shared = new TreeSet<>();
        for (String n : azure) {
            if (n.endsWith(".class") && aws.contains(n)) {
                shared.add(n);
            }
        }
        assertEquals(Set.of(), shared, "no class may exist in both provider jars on the flat classpath");
        for (String banned : List.of("io/configd/common/", "org/agrona/", SHADED + "io/netty/",
                SHADED + "com/azure/core/http/netty/", SHADED + "com/sun/jna/", SHADED + "com/microsoft/aad/msal4jextensions/",
                "META-INF/versions/")) {
            assertFalse(azure.stream().anyMatch(n -> n.startsWith(banned)), "the shaded jar must not carry " + banned);
        }
        for (String required : List.of("io/configd/kms/azure/AzureKeyVaultProviderFactory.class",
                SHADED + "com/azure/security/keyvault/keys/cryptography/CryptographyClient.class",
                SHADED + "com/azure/identity/WorkloadIdentityCredential.class",
                SHADED + "com/azure/identity/ManagedIdentityCredential.class",
                SHADED + "com/azure/core/http/jdk/httpclient/JdkHttpClient.class",
                SHADED + "com/microsoft/aad/msal4j/ManagedIdentityApplication.class",
                SHADED + "reactor/core/publisher/Mono.class",
                SHADED + "org/reactivestreams/Publisher.class",
                SHADED + "com/fasterxml/jackson/databind/ObjectMapper.class",
                SHADED + "org/slf4j/LoggerFactory.class",
                SHADED + "org/slf4j/impl/StaticLoggerBinder.class")) {
            assertTrue(azure.contains(required), "the shaded jar must carry " + required);
        }
        try (JarFile jf = new JarFile(jar("configd.kms.azure.shadedJar").toFile())) {
            assertEquals(Set.of("io.configd.kms.azure.AzureKeyVaultProviderFactory"),
                    serviceLines(jf, "io.configd.common.kms.KmsProviderFactory"));
            assertEquals(Set.of(SHADED.replace('/', '.') + "com.azure.core.http.jdk.httpclient.JdkHttpClientProvider"),
                    serviceLines(jf, SHADED.replace('/', '.') + "com.azure.core.http.HttpClientProvider"),
                    "the HttpClientProvider SPI moved with its package, file name and contents alike");
            for (String name : jf.stream().map(JarEntry::getName).filter(n -> n.startsWith("META-INF/services/")
                    && !n.endsWith("/")).toList()) {
                String service = name.substring("META-INF/services/".length());
                assertTrue(service.startsWith("io.configd."), "an unrelocated service name leaks: " + name);
                for (String impl : serviceLines(jf, service)) {
                    assertTrue(impl.startsWith("io.configd."), name + " names an unrelocated class " + impl);
                    assertTrue(jf.getJarEntry(impl.replace('.', '/') + ".class") != null,
                            name + " names " + impl + ", which the jar does not carry");
                }
            }
        }
    }

    private static Set<String> entries(Path jar) throws IOException {
        try (JarFile jf = new JarFile(jar.toFile())) {
            return jf.stream().map(JarEntry::getName).collect(Collectors.toCollection(HashSet::new));
        }
    }

    private static Set<String> serviceLines(JarFile jf, String service) throws IOException {
        JarEntry e = jf.getJarEntry("META-INF/services/" + service);
        assertNotNull(e, "META-INF/services/" + service + " must survive shading");
        return new String(jf.getInputStream(e).readAllBytes(), StandardCharsets.UTF_8).lines()
                .map(String::trim).filter(l -> !l.isEmpty() && !l.startsWith("#")).collect(Collectors.toSet());
    }

    private static Map<String, Object> factories(ClassLoader loader) throws Exception {
        Class<?> factoryType = Class.forName("io.configd.common.kms.KmsProviderFactory", true, loader);
        assertSame(loader, factoryType.getClassLoader(), "the SPI must come from the isolated copy of configd-common");
        Map<String, Object> out = new HashMap<>();
        for (Iterator<?> it = ServiceLoader.load(factoryType, loader).iterator(); it.hasNext(); ) {
            Object f = it.next();
            assertSame(loader, f.getClass().getClassLoader());
            out.put((String) factoryType.getMethod("type").invoke(f), f);
        }
        return out;
    }

    /** Builds an AWS provider in the same loader (no I/O): its SDK classes link beside the relocated Azure ones. */
    private static void linkAws(ClassLoader loader, Object factory) throws Exception {
        Class<?> configType = Class.forName("io.configd.common.config.ConfigSource", true, loader);
        Class<?> ctxType = Class.forName("io.configd.common.kms.KmsBootContext", true, loader);
        Object cfg = configSource(configType, Map.of("configd.kms.aws.key.id", "alias/configd-root",
                "configd.kms.aws.region", "eu-west-1"));
        Object ctx = ctxType.getConstructor(String.class).newInstance("node-shaded");
        Method create = factory.getClass().getMethod("create", configType, ctxType);
        try (AutoCloseable p = (AutoCloseable) create.invoke(factory, cfg, ctx)) {
            assertTrue(p.toString().contains("eu-west-1"));
        }
        Class.forName("software.amazon.awssdk.services.kms.KmsClient", true, loader);
    }

    /** Everything through the isolated loader's own copies of the SPI types, by reflection. */
    private static void roundTrip(ClassLoader loader, Object factory, Map<String, String> settings) throws Exception {
        assertNotNull(factory, "azure-key-vault was not discovered");
        Class<?> configType = Class.forName("io.configd.common.config.ConfigSource", true, loader);
        Class<?> ctxType = Class.forName("io.configd.common.kms.KmsBootContext", true, loader);
        Class<?> providerType = Class.forName("io.configd.common.kms.KmsProvider", true, loader);
        Class<?> wrappedType = Class.forName("io.configd.common.kms.WrappedKey", true, loader);
        Object cfg = configSource(configType, settings);
        Object ctx = ctxType.getConstructor(String.class).newInstance("node-shaded");
        Method create = factory.getClass().getMethod("create", configType, ctxType);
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
