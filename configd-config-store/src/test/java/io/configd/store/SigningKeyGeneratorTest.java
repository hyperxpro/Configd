package io.configd.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link SigningKeyGenerator}: the key it writes is the one a node loads from {@code --signing-key-file},
 * and an existing key file is never replaced.
 */
class SigningKeyGeneratorTest {

    @TempDir
    Path tempDir;

    @Test
    void generatedKeyIsTheOneANodeLoads() throws Exception {
        Path keyFile = tempDir.resolve("signing-key.bin");

        SigningKeyStore generated = SigningKeyGenerator.generate(keyFile);
        SigningKeyStore loaded = SigningKeyStore.loadOrCreate(keyFile);

        assertEquals(generated.keyId(), loaded.keyId());
        assertArrayEquals(generated.keyPair().getPrivate().getEncoded(),
                loaded.keyPair().getPrivate().getEncoded());
        assertArrayEquals(generated.keyPair().getPublic().getEncoded(),
                loaded.keyPair().getPublic().getEncoded());
        byte[] payload = "delta".getBytes();
        assertTrue(new ConfigSigner(loaded.keyPair()).verify(payload,
                new ConfigSigner(generated.keyPair()).sign(payload)));
    }

    @Test
    void refusesToOverwriteAnExistingKey() throws Exception {
        Path keyFile = tempDir.resolve("signing-key.bin");
        SigningKeyGenerator.generate(keyFile);
        byte[] before = Files.readAllBytes(keyFile);

        IOException refused = assertThrows(IOException.class, () -> SigningKeyGenerator.generate(keyFile));

        assertTrue(refused.getMessage().contains("already exists"), refused.getMessage());
        assertArrayEquals(before, Files.readAllBytes(keyFile), "the existing key must be untouched");
    }

    @Test
    void refusesADanglingSymlinkRatherThanWritingThroughIt() throws Exception {
        Path target = tempDir.resolve("elsewhere.bin");
        Path link = Files.createSymbolicLink(tempDir.resolve("signing-key.bin"), target);

        assertThrows(IOException.class, () -> SigningKeyGenerator.generate(link));

        assertFalse(Files.exists(target), "nothing may be written through the link");
    }

    @Test
    void twoGenerationsProduceDistinctKeys() throws Exception {
        SigningKeyStore a = SigningKeyGenerator.generate(tempDir.resolve("a.bin"));
        SigningKeyStore b = SigningKeyGenerator.generate(tempDir.resolve("b.bin"));

        assertNotEquals(a.keyId(), b.keyId());
        assertFalse(Arrays.equals(a.keyPair().getPrivate().getEncoded(),
                b.keyPair().getPrivate().getEncoded()));
    }
}
