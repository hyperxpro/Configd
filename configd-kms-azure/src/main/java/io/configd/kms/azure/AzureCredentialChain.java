package io.configd.kms.azure;

import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.http.HttpClient;
import com.azure.core.http.policy.ExponentialBackoffOptions;
import com.azure.core.http.policy.HttpLogDetailLevel;
import com.azure.core.http.policy.HttpLogOptions;
import com.azure.core.http.policy.RetryOptions;
import com.azure.core.util.Configuration;
import com.azure.identity.ChainedTokenCredentialBuilder;
import com.azure.identity.ManagedIdentityCredentialBuilder;
import com.azure.identity.WorkloadIdentityCredentialBuilder;

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The credential chain, built explicitly: workload identity (AKS), then managed identity. Not
 * {@code DefaultAzureCredential}, which also walks the environment's client secret or certificate, the shared token
 * cache and the developer tools (Azure CLI, PowerShell, azd, IntelliJ, VS Code): on a server, any of those is a way
 * for a credential that was never meant for Configd to become its Key Vault identity.
 *
 * <p>Both steps are given the operation's HTTP client (no ambient proxy, aborted at the deadline),
 * {@link Configuration#NONE} (so they read nothing from the process themselves) and logging off, and are handed
 * their settings from {@link AmbientIdentity}, which has validated them. A step that is configured but fails (a
 * rejected assertion, say) ends the chain: it does not fall through to the next identity.
 */
final class AzureCredentialChain {

    private static final Logger LOG = Logger.getLogger(AzureCredentialChain.class.getName());

    private AzureCredentialChain() {
    }

    static TokenCredential create(HttpClient http, AzureKeyVaultConfig cfg, AmbientIdentity.Surroundings env) {
        AmbientIdentity.Resolved ambient = AmbientIdentity.resolve(cfg, env);
        List<TokenCredential> steps = new ArrayList<>();
        List<String> described = new ArrayList<>();
        HttpLogOptions noLogging = new HttpLogOptions().setLogLevel(HttpLogDetailLevel.NONE);
        RetryOptions retry = retryOptions();
        AmbientIdentity.WorkloadIdentity wi = ambient.workloadIdentity();
        if (wi != null) {
            WorkloadIdentityCredentialBuilder b = new WorkloadIdentityCredentialBuilder()
                    // First: configuration() reloads the authority host from the configuration it is given, so any
                    // authorityHost() set before it is silently reset to the public cloud.
                    .configuration(Configuration.NONE)
                    .tenantId(wi.tenantId())
                    .clientId(wi.clientId())
                    .tokenFilePath(wi.tokenFile())
                    .authorityHost(wi.authorityHost())
                    .httpClient(http)
                    .httpLogOptions(noLogging)
                    .retryOptions(retry);
            if (!cfg.instanceDiscovery()) {
                b.disableInstanceDiscovery();
            }
            steps.add(b.build());
            described.add("workload identity (client " + wi.clientId() + ", tenant " + wi.tenantId() + ", authority "
                    + AzureKeyVaultConfig.origin(java.net.URI.create(wi.authorityHost())) + " from " + wi.origin() + ")");
        }
        AmbientIdentity.ManagedIdentity mi = ambient.managedIdentity();
        ManagedIdentityCredentialBuilder m = new ManagedIdentityCredentialBuilder()
                .configuration(Configuration.NONE)
                .httpClient(http)
                .httpLogOptions(noLogging)
                .retryOptions(retry);
        if (mi.clientId() != null) {
            m.clientId(mi.clientId());
        }
        steps.add(m.build());
        described.add("managed identity (" + mi.source() + " at " + AzureKeyVaultConfig.origin(mi.endpoint())
                + " from " + mi.origin() + ", " + (mi.clientId() == null ? "system-assigned"
                : "user-assigned client " + mi.clientId()) + ")");
        LOG.log(Level.INFO, "Azure Key Vault provider: credential chain " + String.join(", then ", described));
        return new ChainedTokenCredentialBuilder().addAll(steps).build();
    }

    /** Explicit so AZURE_REQUEST_RETRY_COUNT and friends cannot change it; the operation deadline bounds it anyway. */
    static RetryOptions retryOptions() {
        return new RetryOptions(new ExponentialBackoffOptions()
                .setMaxRetries(2)
                .setBaseDelay(Duration.ofMillis(200))
                .setMaxDelay(Duration.ofSeconds(2)));
    }

    /**
     * Drops the tenant a Key Vault authentication challenge names, so every token is requested for the tenant the
     * credential itself is configured with. A vault host cannot steer which tenant the node authenticates to, and
     * the credential's own tenant-mismatch check (which a 401 challenge would otherwise trip) never applies.
     */
    static final class TenantPinned implements TokenCredential {

        private final TokenCredential delegate;

        TenantPinned(TokenCredential delegate) {
            this.delegate = delegate;
        }

        @Override
        public Mono<AccessToken> getToken(TokenRequestContext request) {
            return delegate.getToken(pin(request));
        }

        @Override
        public AccessToken getTokenSync(TokenRequestContext request) {
            return delegate.getTokenSync(pin(request));
        }

        private static TokenRequestContext pin(TokenRequestContext request) {
            return new TokenRequestContext()
                    .setScopes(request.getScopes())
                    .setClaims(request.getClaims())
                    .setCaeEnabled(request.isCaeEnabled());
        }

        @Override
        public String toString() {
            return "TenantPinned[" + delegate.getClass().getSimpleName() + "]";
        }
    }
}
