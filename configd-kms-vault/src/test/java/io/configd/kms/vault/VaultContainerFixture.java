package io.configd.kms.vault;

import org.testcontainers.containers.Container;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.vault.VaultContainer;

import java.time.Duration;

/**
 * A dev-mode {@code hashicorp/vault} container provisioned the way the Vault ITs need it: the transit engine,
 * two named AES-256-GCM keys (the second is the "wrong key" for the contract suite), AppRole enabled, and a
 * policy-bound role whose role id and secret id are minted at start. Dev mode is auto-unsealed with a known
 * root token; the provider under test only ever authenticates via AppRole.
 */
final class VaultContainerFixture implements AutoCloseable {

    static final String ROOT_TOKEN = "root-dev-token";
    static final String MOUNT = "transit";
    static final String KEY = "configd-root-kek";
    static final String OTHER_KEY = "configd-other-kek";
    private static final String ROLE = "configd";

    private final VaultContainer<?> vault;
    private final String roleId;
    private final String secretId;

    private VaultContainerFixture(VaultContainer<?> vault, String roleId, String secretId) {
        this.vault = vault;
        this.roleId = roleId;
        this.secretId = secretId;
    }

    static VaultContainerFixture start() throws Exception {
        VaultContainer<?> vault = new VaultContainer<>(
                DockerImageName.parse("hashicorp/vault:1.13").asCompatibleSubstituteFor("vault"))
                .withVaultToken(ROOT_TOKEN)
                .withStartupTimeout(Duration.ofMinutes(3))
                .withInitCommand(
                        "secrets enable transit",
                        "write -f " + MOUNT + "/keys/" + KEY + " type=aes256-gcm96",
                        "write -f " + MOUNT + "/keys/" + OTHER_KEY + " type=aes256-gcm96",
                        "auth enable approle");
        vault.start();
        try {
            exec(vault, "sh", "-c", "echo 'path \"" + MOUNT + "/*\" { capabilities = [\"create\",\"read\",\"update\"] }' "
                    + "| VAULT_ADDR=http://127.0.0.1:8200 VAULT_TOKEN=" + ROOT_TOKEN + " vault policy write configd -");
            exec(vault, "vault", "write", "auth/approle/role/" + ROLE,
                    "token_policies=configd", "secret_id_ttl=60m", "token_ttl=60m", "token_max_ttl=60m");
            String roleId = exec(vault, "vault", "read", "-field=role_id", "auth/approle/role/" + ROLE + "/role-id").trim();
            String secretId = exec(vault, "vault", "write", "-f", "-field=secret_id",
                    "auth/approle/role/" + ROLE + "/secret-id").trim();
            if (roleId.isEmpty() || secretId.isEmpty()) {
                throw new IllegalStateException("could not mint AppRole credentials");
            }
            return new VaultContainerFixture(vault, roleId, secretId);
        } catch (Exception e) {
            vault.stop();
            throw e;
        }
    }

    private static String exec(VaultContainer<?> vault, String... cmd) throws Exception {
        Container.ExecResult r = vault.execInContainer(cmd);
        if (r.getExitCode() != 0) {
            throw new IllegalStateException("vault exec failed: " + String.join(" ", cmd)
                    + " -> " + r.getStderr() + r.getStdout());
        }
        return r.getStdout();
    }

    String address() {
        return vault.getHttpHostAddress();
    }

    String roleId() {
        return roleId;
    }

    String secretId() {
        return secretId;
    }

    /** Rotates {@code key} with the root token, out of band from the provider under test. */
    void rotate(String key) throws Exception {
        exec(vault, "vault", "write", "-f", MOUNT + "/keys/" + key + "/rotate");
    }

    @Override
    public void close() {
        vault.stop();
    }
}
