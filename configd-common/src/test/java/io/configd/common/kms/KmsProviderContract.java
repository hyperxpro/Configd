package io.configd.common.kms;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The behavioural contract every {@link KmsProvider} must meet, written once and run against each provider
 * by subclassing. It turns the R1-R5 prose on {@link KmsProvider} into executable cases: a provider module
 * extends this class, supplies the hooks below, and inherits every case.
 *
 * <h2>Capabilities</h2>
 * Not every case applies to every provider: {@code local} has no network and no authenticated ciphertext.
 * A provider declares what it has via {@link #capabilities()}; a case that needs a missing capability is
 * reported as <em>skipped</em> (a JUnit assumption), never silently passed. Declaring a capability obliges
 * the provider to implement the hooks that capability needs - their defaults fail loudly.
 *
 * <h2>Cases</h2>
 * <ol>
 *   <li>round-trip: provision, then a fresh instance unwraps to identical bytes; re-seal also round-trips</li>
 *   <li>wrong context/AAD is rejected</li>
 *   <li>wrong key is rejected</li>
 *   <li>tampered ciphertext is rejected - never unwrapped to a different key</li>
 *   <li>an unreachable endpoint fails closed with {@link KmsUnavailableException}</li>
 *   <li>timeouts are bounded end to end: connect phase, no response, and a body that never finishes</li>
 *   <li>bad credentials fail closed with a clear, secret-free message</li>
 *   <li>after a backend KEK rotation, old carriers still unwrap</li>
 *   <li>a failed re-seal leaves the old carrier valid</li>
 *   <li>a carrier sealed by a different provider is refused before any I/O</li>
 *   <li>no key material or credential appears in any {@code toString}, exception message or cause chain</li>
 *   <li>key material the backend echoes back from a seal/unseal call never reaches a failure</li>
 * </ol>
 */
public abstract class KmsProviderContract {

    public enum Capability {
        /** The carrier is an authenticated seal: a wrong key, a wrong context and tampering are detectable. */
        AUTHENTICATED_CARRIER,
        /** The provider calls a remote backend, so endpoints, deadlines and credentials apply. */
        REMOTE_BACKEND,
        /** The backend KEK can be rotated, and carriers sealed before the rotation must still unwrap. */
        BACKEND_ROTATION
    }

    /** Shortest needle the secret scan looks for; anything shorter matches by coincidence. */
    private static final int MIN_NEEDLE = 8;

    // ---------------------------------------------------------------- hooks

    protected abstract Set<Capability> capabilities();

    /**
     * A fresh, correctly configured provider. Called once per use, so "a fresh instance" means a restart.
     * Give it (and the other backend-facing hooks) a generous timeout: the functional cases are not latency
     * tests, and only {@link #providerAt} endpoints are held to {@link #configuredTimeout()}.
     */
    protected abstract KmsProvider provider() throws Exception;

    /** {@link Capability#AUTHENTICATED_CARRIER}: same key and credentials, different bound context/AAD. */
    protected KmsProvider wrongContextProvider() throws Exception {
        throw missingHook("wrongContextProvider", Capability.AUTHENTICATED_CARRIER);
    }

    /** {@link Capability#AUTHENTICATED_CARRIER}: same credentials and context, a different (existing) KEK. */
    protected KmsProvider wrongKeyProvider() throws Exception {
        throw missingHook("wrongKeyProvider", Capability.AUTHENTICATED_CARRIER);
    }

    /** {@link Capability#REMOTE_BACKEND}: the real backend, but credentials it rejects. */
    protected KmsProvider badCredentialProvider() throws Exception {
        throw missingHook("badCredentialProvider", Capability.REMOTE_BACKEND);
    }

    /**
     * {@link Capability#REMOTE_BACKEND}: the provider's normal configuration and credentials, but every
     * backend call sent to {@code endpoint}, with {@link #configuredTimeout()} as its timeout.
     */
    protected KmsProvider providerAt(URI endpoint) throws Exception {
        throw missingHook("providerAt", Capability.REMOTE_BACKEND);
    }

    /** {@link Capability#REMOTE_BACKEND}: the timeout {@link #providerAt} providers are configured with. */
    protected Duration configuredTimeout() {
        throw missingHook("configuredTimeout", Capability.REMOTE_BACKEND);
    }

    /**
     * {@link Capability#REMOTE_BACKEND}: credentials the backend ACCEPTS, but every call that carries key
     * material (seal, unseal, re-seal) is answered with an error whose body echoes the request - what an
     * echoing proxy or a verbose backend error does. The {@link HostileHttpEndpoint} echo fixtures cannot
     * cover this: a provider that authenticates first fails there at the authentication step, so the
     * request that carries the key material is never sent to them.
     */
    protected KmsProvider materialEchoingProvider() throws Exception {
        throw missingHook("materialEchoingProvider", Capability.REMOTE_BACKEND);
    }

    /** {@link Capability#BACKEND_ROTATION}: rotate the KEK {@link #provider()} seals under, at the backend. */
    protected void rotateBackend() throws Exception {
        throw missingHook("rotateBackend", Capability.BACKEND_ROTATION);
    }

    /** Every credential string any hook provider is configured with or is issued; scanned for in case 11. */
    protected Collection<String> knownSecrets() {
        return List.of();
    }

    /** Raw secret bytes the providers hold (e.g. a signing key); scanned for in several encodings. */
    protected Collection<byte[]> knownSecretBytes() {
        return List.of();
    }

    /** A case-insensitive word a credential failure's message must contain, so an operator can act on it. */
    protected String credentialFailureHint() {
        return "credential";
    }

    /**
     * The exception a foreign-provider carrier is refused with. {@link KmsUnavailableException} unless the
     * provider's {@code unwrap} is declared without the checked exception, as {@code local}'s is.
     */
    protected Class<? extends Exception> foreignCarrierRejection() {
        return KmsUnavailableException.class;
    }

    /** Scheduling slack allowed beyond {@link #configuredTimeout()} before a bounded call counts as hung. */
    protected Duration deadlineSlack() {
        return Duration.ofMillis(1500);
    }

    /** An endpoint nothing listens on. Defaults to a loopback port that was just bound and released. */
    protected URI unreachableEndpoint() throws IOException {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return URI.create("http://127.0.0.1:" + s.getLocalPort());
        }
    }

    /** Corruptions of a carrier's ciphertext, each of which must be refused. */
    protected List<byte[]> tamperings(byte[] ct) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (ct.length > 0) {
            for (int pos : new int[]{0, ct.length / 4, ct.length / 2, (3 * ct.length) / 4, ct.length - 1}) {
                byte[] flipped = ct.clone();
                flipped[pos] ^= 0x01;
                out.put("flip@" + pos, flipped);
            }
            out.put("truncate-1", Arrays.copyOf(ct, ct.length - 1));
            out.put("truncate-half", Arrays.copyOf(ct, ct.length / 2));
            out.put("empty", new byte[0]);
        }
        byte[] extended = Arrays.copyOf(ct, ct.length + 4);
        Arrays.fill(extended, ct.length, extended.length, (byte) 'A');
        out.put("extend", extended);
        return new ArrayList<>(out.values());
    }

    // ---------------------------------------------------------------- cases

    @Test
    void c01_roundTripsThroughAFreshInstance() throws Exception {
        KmsProvider.Provisioned prov;
        byte[] original;
        try (KmsProvider p = provider()) {
            assertEquals(p.type(), p.currentKeyId().providerType(), "currentKeyId names this provider");
            prov = p.generateRootKey();
            original = material(prov.rootKey());
            assertTrue(original.length >= 16, "a root key of at least 128 bits");
            assertEquals(p.type(), prov.wrapped().keyId().providerType(), "the carrier names its sealer");
        }
        try (KmsProvider restarted = provider()) {
            assertArrayEquals(original, material(restarted.unwrap(prov.wrapped())),
                    "a fresh instance (a restart) unwraps the persisted carrier to the identical key");
        }
        WrappedKey resealed;
        try (KmsProvider p = provider()) {
            resealed = p.wrap(prov.rootKey());
            assertEquals(p.type(), resealed.keyId().providerType());
        }
        try (KmsProvider p = provider()) {
            assertArrayEquals(original, material(p.unwrap(resealed)), "a re-sealed carrier unwraps too");
        }
    }

    @Test
    void c02_wrongContextIsRejected() throws Exception {
        require(Capability.AUTHENTICATED_CARRIER);
        WrappedKey wrapped = provision().wrapped();
        try (KmsProvider other = wrongContextProvider()) {
            assertThrows(KmsUnavailableException.class, () -> other.unwrap(wrapped),
                    "a carrier must not unwrap under a different bound context (relocation defence)");
        }
    }

    @Test
    void c03_wrongKeyIsRejected() throws Exception {
        require(Capability.AUTHENTICATED_CARRIER);
        WrappedKey wrapped = provision().wrapped();
        try (KmsProvider other = wrongKeyProvider()) {
            assertThrows(KmsUnavailableException.class, () -> other.unwrap(wrapped),
                    "a carrier must not unwrap under a different KEK");
        }
    }

    @Test
    void c04_tamperedCiphertextIsRejected() throws Exception {
        require(Capability.AUTHENTICATED_CARRIER);
        WrappedKey wrapped = provision().wrapped();
        byte[] ct = wrapped.ciphertext();
        List<byte[]> mutations = tamperings(ct);
        assertFalse(mutations.isEmpty());
        try (KmsProvider p = provider()) {
            for (byte[] mutated : mutations) {
                WrappedKey tampered = new WrappedKey(wrapped.keyId(), mutated, wrapped.context());
                assertThrows(KmsUnavailableException.class, () -> p.unwrap(tampered),
                        "a tampered carrier must be refused, never unwrapped (mutation length " + mutated.length
                                + " of " + ct.length + ")");
            }
        }
    }

    @Test
    void c05_unreachableEndpointFailsClosed() throws Exception {
        require(Capability.REMOTE_BACKEND);
        KmsProvider.Provisioned prov = provision();
        try (KmsProvider dead = providerAt(unreachableEndpoint())) {
            assertThrows(KmsUnavailableException.class, dead::generateRootKey);
            assertThrows(KmsUnavailableException.class, () -> dead.unwrap(prov.wrapped()));
            assertThrows(KmsUnavailableException.class, () -> dead.wrap(prov.rootKey()));
            assertOnlyUnavailable(dead::healthCheck);
        }
    }

    @Test
    void c06a_connectPhaseTimeoutIsBounded() throws Exception {
        require(Capability.REMOTE_BACKEND);
        KmsProvider.Provisioned prov = provision();
        try (ConnectBlackHole hole = new ConnectBlackHole()) {
            assertBoundedFailures(hole.uri(), prov, (hole.saturated() ? "SYN-dropping" : "never-accepting")
                    + " endpoint");
        }
    }

    @Test
    void c06b_noResponseTimeoutIsBounded() throws Exception {
        require(Capability.REMOTE_BACKEND);
        KmsProvider.Provisioned prov = provision();
        try (HostileHttpEndpoint silent = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.SILENT)) {
            assertBoundedFailures(silent.uri(), prov, "silent endpoint");
        }
    }

    @Test
    void c06c_slowBodyTimeoutIsBounded() throws Exception {
        require(Capability.REMOTE_BACKEND);
        KmsProvider.Provisioned prov = provision();
        try (HostileHttpEndpoint drip = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.DRIP_BODY)) {
            assertBoundedFailures(drip.uri(), prov, "body-dripping endpoint");
        }
    }

    @Test
    void c07_badCredentialsFailClosedWithAClearSecretFreeMessage() throws Exception {
        require(Capability.REMOTE_BACKEND);
        KmsProvider.Provisioned prov = provision();
        try (KmsProvider bad = badCredentialProvider()) {
            List<Executable> ops = List.of(bad::generateRootKey, () -> bad.unwrap(prov.wrapped()),
                    () -> bad.wrap(prov.rootKey()));
            Set<String> needles = needles(material(prov.rootKey()));
            for (Executable op : ops) {
                KmsUnavailableException e = assertThrows(KmsUnavailableException.class, op);
                String msg = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
                assertTrue(msg.contains(credentialFailureHint().toLowerCase(Locale.ROOT)),
                        "a credential failure must say so, was: " + e.getMessage());
                assertNoNeedle("credential failure", render(e), needles);
            }
        }
    }

    @Test
    void c08_oldCarrierUnwrapsAfterBackendRotation() throws Exception {
        require(Capability.BACKEND_ROTATION);
        KmsProvider.Provisioned prov = provision();
        byte[] original = material(prov.rootKey());
        rotateBackend();
        try (KmsProvider p = provider()) {
            assertArrayEquals(original, material(p.unwrap(prov.wrapped())),
                    "a carrier sealed before the rotation must still unwrap");
        }
        WrappedKey resealed;
        try (KmsProvider p = provider()) {
            resealed = p.wrap(prov.rootKey());
        }
        try (KmsProvider p = provider()) {
            assertArrayEquals(original, material(p.unwrap(resealed)), "a post-rotation re-seal unwraps");
            assertArrayEquals(original, material(p.unwrap(prov.wrapped())), "and the old carrier still does");
        }
    }

    @Test
    void c09_failedResealLeavesTheOldCarrierValid() throws Exception {
        require(Capability.REMOTE_BACKEND);
        KmsProvider.Provisioned prov = provision();
        byte[] original = material(prov.rootKey());
        WrappedKey before = prov.wrapped();
        try (KmsProvider failing = providerAt(unreachableEndpoint())) {
            assertThrows(KmsUnavailableException.class, () -> failing.wrap(prov.rootKey()));
        }
        try (HostileHttpEndpoint drip = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.DRIP_BODY);
             KmsProvider stalled = providerAt(drip.uri())) {
            assertThrows(KmsUnavailableException.class, () -> stalled.wrap(prov.rootKey()));
        }
        assertFalse(prov.rootKey().isDestroyed(), "a failed re-seal must not consume the caller's root key");
        assertEquals(before, prov.wrapped(), "the old carrier is unchanged");
        try (KmsProvider p = provider()) {
            assertArrayEquals(original, material(p.unwrap(before)), "and still unwraps");
        }
    }

    @Test
    void c10_foreignProviderCarrierIsRefusedBeforeAnyIo() throws Exception {
        String self;
        try (KmsProvider p = provider()) {
            self = p.type();
        }
        List<WrappedKey> foreign = new ArrayList<>();
        for (String other : new LinkedHashSet<>(List.of("aws-kms", "azure-key-vault",
                self.equals("local") ? "vault-transit" : "local", self.toUpperCase(Locale.ROOT), self + " "))) {
            if (!other.equals(self)) {
                foreign.add(new WrappedKey(new KeyId(other, "ref", 1),
                        "vault:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA".getBytes(StandardCharsets.UTF_8), Map.of()));
            }
        }
        if (capabilities().contains(Capability.REMOTE_BACKEND)) {
            // A silent endpoint both counts connections and would hang any call that reached it, so a
            // refusal that returns promptly with zero connections proves no I/O happened.
            try (HostileHttpEndpoint watch = new HostileHttpEndpoint(HostileHttpEndpoint.Behavior.SILENT);
                 KmsProvider p = providerAt(watch.uri())) {
                for (WrappedKey carrier : foreign) {
                    assertForeignRefused(p, carrier, self);
                }
                assertEquals(0, watch.connections(), "a foreign carrier must be refused before any network I/O");
            }
        } else {
            try (KmsProvider p = provider()) {
                for (WrappedKey carrier : foreign) {
                    assertForeignRefused(p, carrier, self);
                }
            }
        }
    }

    @Test
    void c11_noSecretInToStringOrAnyFailure() throws Exception {
        KmsProvider.Provisioned prov = provision();
        Set<String> needles = needles(material(prov.rootKey()));

        Map<String, String> surfaces = new LinkedHashMap<>();
        try (KmsProvider p = provider()) {
            surfaces.put("provider.toString", p.toString());
            surfaces.put("currentKeyId.toString", p.currentKeyId().toString());
        }
        surfaces.put("provisioned.toString", prov.toString());
        surfaces.put("rootKey.toString", prov.rootKey().toString());
        surfaces.put("wrapped.toString", prov.wrapped().toString());

        List<Throwable> failures = new ArrayList<>();
        try (KmsProvider p = provider()) {
            collect(failures, () -> p.unwrap(new WrappedKey(new KeyId("foreign-kms", "x", 1), new byte[4], Map.of())));
        }
        if (capabilities().contains(Capability.AUTHENTICATED_CARRIER)) {
            try (KmsProvider p = wrongContextProvider()) {
                collect(failures, () -> p.unwrap(prov.wrapped()));
            }
            try (KmsProvider p = wrongKeyProvider()) {
                collect(failures, () -> p.unwrap(prov.wrapped()));
            }
            try (KmsProvider p = provider()) {
                for (byte[] mutated : tamperings(prov.wrapped().ciphertext())) {
                    collect(failures, () -> p.unwrap(new WrappedKey(prov.wrapped().keyId(), mutated,
                            prov.wrapped().context())));
                }
            }
        }
        if (capabilities().contains(Capability.REMOTE_BACKEND)) {
            try (KmsProvider p = badCredentialProvider()) {
                collect(failures, p::generateRootKey);
                collect(failures, () -> p.unwrap(prov.wrapped()));
            }
            try (KmsProvider p = providerAt(unreachableEndpoint())) {
                collect(failures, () -> p.wrap(prov.rootKey()));
            }
            // Endpoints that echo the request back in every way a response can carry it.
            for (HostileHttpEndpoint.Behavior b : List.of(HostileHttpEndpoint.Behavior.ECHO_TEXT_ERROR,
                    HostileHttpEndpoint.Behavior.ECHO_JSON_ERROR, HostileHttpEndpoint.Behavior.ECHO_AS_STATUS_LINE)) {
                try (HostileHttpEndpoint echo = new HostileHttpEndpoint(b); KmsProvider p = providerAt(echo.uri())) {
                    collect(failures, p::generateRootKey);
                    collect(failures, () -> p.unwrap(prov.wrapped()));
                    collect(failures, () -> p.wrap(prov.rootKey()));
                }
            }
        }
        assertFalse(failures.isEmpty());
        for (int i = 0; i < failures.size(); i++) {
            surfaces.put("failure[" + i + "]", render(failures.get(i)));
        }
        surfaces.forEach((where, text) -> assertNoNeedle(where, text, needles));
    }

    @Test
    void c12_keyMaterialEchoedByTheBackendNeverReachesAFailure() throws Exception {
        require(Capability.REMOTE_BACKEND);
        KmsProvider.Provisioned prov = provision();
        Set<String> needles = needles(material(prov.rootKey()));
        try (KmsProvider p = materialEchoingProvider()) {
            KmsUnavailableException reseal = assertThrows(KmsUnavailableException.class, () -> p.wrap(prov.rootKey()),
                    "a re-seal answered by an echoing error must fail closed");
            assertNoNeedle("echoed re-seal failure", render(reseal), needles);
            KmsUnavailableException unseal = assertThrows(KmsUnavailableException.class,
                    () -> p.unwrap(prov.wrapped()), "an unseal answered by an echoing error must fail closed");
            assertNoNeedle("echoed unseal failure", render(unseal), needles);
        }
    }

    // ---------------------------------------------------------------- helpers

    private KmsProvider.Provisioned provision() throws Exception {
        try (KmsProvider p = provider()) {
            return p.generateRootKey();
        }
    }

    private void require(Capability c) {
        assumeTrue(capabilities().contains(c), () -> "provider does not declare " + c);
    }

    private static UnsupportedOperationException missingHook(String hook, Capability c) {
        return new UnsupportedOperationException("a provider declaring " + c + " must override " + hook + "()");
    }

    private static byte[] material(RootKey key) {
        return key.withMaterial(byte[]::clone);
    }

    private void assertBoundedFailures(URI endpoint, KmsProvider.Provisioned prov, String what) throws Exception {
        long budgetMs = configuredTimeout().plus(deadlineSlack()).toMillis();
        try (KmsProvider p = providerAt(endpoint)) {
            Map<String, Executable> ops = new LinkedHashMap<>();
            ops.put("generateRootKey", p::generateRootKey);
            ops.put("unwrap", () -> p.unwrap(prov.wrapped()));
            ops.put("wrap", () -> p.wrap(prov.rootKey()));
            for (Map.Entry<String, Executable> op : ops.entrySet()) {
                long t0 = System.nanoTime();
                assertThrows(KmsUnavailableException.class, op.getValue(), op.getKey() + " against a " + what);
                long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
                assertTrue(elapsedMs <= budgetMs, op.getKey() + " against a " + what + " took " + elapsedMs
                        + " ms; the configured " + configuredTimeout().toMillis() + " ms timeout must bound it"
                        + " end to end (budget incl. slack " + budgetMs + " ms)");
            }
            long t0 = System.nanoTime();
            assertOnlyUnavailable(p::healthCheck);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(elapsedMs <= budgetMs, "healthCheck against a " + what + " took " + elapsedMs + " ms");
        }
    }

    /** healthCheck may legitimately be a no-op, but if it fails it must fail closed. */
    private static void assertOnlyUnavailable(Executable op) {
        try {
            op.execute();
        } catch (KmsUnavailableException expected) {
            // fail closed
        } catch (Throwable t) {
            fail("expected KmsUnavailableException or success, got " + t.getClass().getName(), t);
        }
    }

    private void assertForeignRefused(KmsProvider p, WrappedKey carrier, String self) {
        long t0 = System.nanoTime();
        Exception e = assertThrows(Exception.class, () -> p.unwrap(carrier));
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertInstanceOf(foreignCarrierRejection(), e, "foreign carrier from '" + carrier.keyId().providerType()
                + "' must be refused with " + foreignCarrierRejection().getSimpleName());
        String msg = String.valueOf(e.getMessage());
        assertTrue(msg.contains("'" + carrier.keyId().providerType() + "'") && msg.contains("'" + self + "'"),
                "the refusal must name both the sealing and the configured provider, was: " + msg);
        assertTrue(elapsedMs < 1000, "a foreign carrier must be refused immediately, took " + elapsedMs + " ms");
    }

    private static void collect(List<Throwable> into, Executable op) {
        try {
            op.execute();
        } catch (Throwable t) {
            into.add(t);
        }
    }

    /** Message, class and stack of the whole chain, causes and suppressed included: all of it reaches a log. */
    private static String render(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private Set<String> needles(byte[] rootMaterial) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : knownSecrets()) {
            if (s.length() >= MIN_NEEDLE) {
                out.add(s);
            }
        }
        List<byte[]> bytes = new ArrayList<>(knownSecretBytes());
        bytes.add(rootMaterial);
        for (byte[] b : bytes) {
            out.addAll(encodings(b));
        }
        return out;
    }

    private static Set<String> encodings(byte[] b) {
        Set<String> out = new LinkedHashSet<>();
        if (b.length * 2 < MIN_NEEDLE) {
            return out;
        }
        out.add(HexFormat.of().formatHex(b));
        out.add(HexFormat.of().withUpperCase().formatHex(b));
        String b64 = Base64.getEncoder().withoutPadding().encodeToString(b);
        out.add(b64);
        out.add(Base64.getUrlEncoder().withoutPadding().encodeToString(b));
        // The same base64 after the escaping a leak path typically applies on the way to a message: a JSON
        // writer that escapes '/', and percent-encoding (a query string, a form body, a URL in an error).
        out.add(b64.replace("/", "\\/"));
        out.add(b64.replace("+", "%2B").replace("/", "%2F"));
        out.add(Arrays.toString(b));
        out.add(new String(b, StandardCharsets.ISO_8859_1));
        return out;
    }

    private static void assertNoNeedle(String where, String text, Set<String> needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                fail(where + " leaks a known secret (" + needle.length() + " chars, starting '"
                        + needle.substring(0, 3) + "...'):\n" + text);
            }
        }
    }
}
