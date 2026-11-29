package io.configd.store;

import io.configd.common.Clock;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deterministic generator for the frozen v1 {@link ConfigStateMachine#snapshot()} fixtures replayed by
 * {@link StateMachineSnapshotWireCompatTest}: the state-machine snapshot body that rides inside every Raft
 * snapshot blob and InstallSnapshot, and that {@code restore-conformance-check.sh} hashes. Written by the
 * production state machine after applying a fixed command history through {@link CommandCodec}, once
 * unsigned (signingEpoch 0) and once with a delta signer (a non-zero signingEpoch in the trailer). The
 * signer's key is random, but no key material, signature or nonce reaches the snapshot; only the epoch
 * count does. The checked-in bytes under {@code src/test/resources/state-machine-snapshot-fixtures/v1/}
 * were produced by {@link #main} and are frozen.
 */
final class FrozenStateMachineSnapshotFixtures {

    static final String RESOURCE_ROOT = "state-machine-snapshot-fixtures/v1";
    static final List<String> POSTURES = List.of("unsigned", "signed");
    static final String FILE = "snapshot.bin";

    /** "Aa" and "BB" share a hashCode; "�" and the emoji sort differently in UTF-8 and UTF-16. */
    static final String EMOJI_KEY = "cfg/😀";
    static final String REPLACEMENT_KEY = "cfg/�";
    static final String ACL_TEXT = "format 1\nrole admin read,write,admin\n";
    static final byte[] BINARY = {0x00, (byte) 0xFF, 0x7F, (byte) 0x80, 0x0A};

    /** The store contents every fixture must restore to. */
    static final Map<String, byte[]> EXPECTED_STATE = expectedState();

    /** The sequence advances once per mutating command; the three-put batch counts once. */
    static final long EXPECTED_SEQUENCE = 8;

    private FrozenStateMachineSnapshotFixtures() {}

    private static Map<String, byte[]> expectedState() {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put("cfg/alpha", utf8("v2"));
        m.put("Aa", utf8("collide-1"));
        m.put("BB", utf8("collide-2"));
        m.put("_acl/roles/admin", utf8(ACL_TEXT));
        m.put("cfg/empty", new byte[0]);
        m.put("cfg/binary", BINARY);
        m.put(EMOJI_KEY, utf8("emoji"));
        m.put(REPLACEMENT_KEY, utf8("replacement"));
        return m;
    }

    /** Builds the state machine for {@code posture} and applies the fixed history. */
    static ConfigStateMachine build(String posture) {
        Clock fixed = new Clock() {
            @Override public long currentTimeMillis() { return 1_767_225_600_000L; } // 2026-01-01T00:00:00Z
            @Override public long nanoTime() { return 0L; }
        };
        ConfigStateMachine sm = switch (posture) {
            case "unsigned" -> new ConfigStateMachine(new VersionedConfigStore(), fixed);
            case "signed" -> new ConfigStateMachine(new VersionedConfigStore(), fixed, signer());
            default -> throw new IllegalArgumentException(posture);
        };
        long index = 1;
        sm.apply(index++, 1, CommandCodec.encodePut("cfg/alpha", utf8("v1")));
        sm.apply(index++, 1, CommandCodec.encodePut("Aa", utf8("collide-1")));
        sm.apply(index++, 1, CommandCodec.encodePut("BB", utf8("collide-2")));
        sm.apply(index++, 1, CommandCodec.encodeBatch(List.of(
                new ConfigMutation.Put("_acl/roles/admin", utf8(ACL_TEXT)),
                new ConfigMutation.Put("cfg/empty", new byte[0]),
                new ConfigMutation.Put("cfg/binary", BINARY))));
        sm.apply(index++, 2, CommandCodec.encodeDelete("cfg/alpha"));
        sm.apply(index++, 2, CommandCodec.encodePut("cfg/alpha", utf8("v2")));
        sm.apply(index++, 2, CommandCodec.encodePut(EMOJI_KEY, utf8("emoji")));
        sm.apply(index, 2, CommandCodec.encodePut(REPLACEMENT_KEY, utf8("replacement")));
        return sm;
    }

    static byte[] read(String posture) {
        String resource = RESOURCE_ROOT + "/" + posture + "/" + FILE;
        try (InputStream in = FrozenStateMachineSnapshotFixtures.class.getClassLoader()
                .getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("frozen fixture missing from the test classpath: " + resource);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Seeds a NEW format-version directory, e.g.
     * {@code src/test/resources/state-machine-snapshot-fixtures/v1}. Refuses a directory that already
     * exists: a released version's fixtures are never regenerated.
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("usage: FrozenStateMachineSnapshotFixtures <versionDir>");
        }
        Path root = Path.of(args[0]);
        if (Files.exists(root)) {
            throw new IllegalStateException(root + " already exists; frozen fixtures are never regenerated");
        }
        for (String posture : POSTURES) {
            Path dir = Files.createDirectories(root.resolve(posture));
            Files.write(dir.resolve(FILE), build(posture).snapshot());
        }
        System.out.println("wrote " + root);
    }

    private static ConfigSigner signer() {
        try {
            return new ConfigSigner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
