package io.configd.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;

/**
 * Generates a fresh cluster signing key in the {@link SigningKeyStore} format, for an operator or a
 * provisioning job to hand to every control-plane node as {@code --signing-key-file}. The key must live
 * outside the data directory (ADR-0044), so a node cannot generate it into its own volume at boot; this
 * is the tool that makes one without a JDK or the source tree. Never overwrites: replacing the cluster key
 * would leave every node's at-rest data keyed to a key that no longer exists.
 */
public final class SigningKeyGenerator {

    private SigningKeyGenerator() {
    }

    public static SigningKeyStore generate(Path keyFile) throws IOException, GeneralSecurityException {
        if (Files.exists(keyFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("signing key file already exists: " + keyFile
                    + " (refusing to overwrite a cluster signing key)");
        }
        return SigningKeyStore.generateAndWrite(keyFile);
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: SigningKeyGenerator <signing-key.bin>");
            System.exit(1);
        }
        try {
            SigningKeyStore store = generate(Path.of(args[0]));
            System.out.println("Generated Ed25519 signing key " + SigningKeyStore.format(store.keyId())
                    + " at " + args[0]);
        } catch (Exception e) {
            System.err.println("Generation failed: " + e.getMessage());
            System.exit(1);
        }
    }
}
