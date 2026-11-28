package io.configd.kms.azure;

import io.configd.common.config.ConfigSource;
import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderFactory;

public final class AzureKeyVaultProviderFactory implements KmsProviderFactory {

    @Override
    public String type() {
        return AzureKeyVaultProvider.TYPE;
    }

    @Override
    public KmsProvider create(ConfigSource cfg, KmsBootContext ctx) {
        return new AzureKeyVaultProvider(AzureKeyVaultConfig.parse(cfg, ctx));
    }
}
