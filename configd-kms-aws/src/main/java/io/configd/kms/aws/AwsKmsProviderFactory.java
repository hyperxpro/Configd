package io.configd.kms.aws;

import io.configd.common.config.ConfigSource;
import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderFactory;

public final class AwsKmsProviderFactory implements KmsProviderFactory {

    @Override
    public String type() {
        return AwsKmsProvider.TYPE;
    }

    @Override
    public KmsProvider create(ConfigSource cfg, KmsBootContext ctx) {
        return new AwsKmsProvider(AwsKmsConfig.parse(cfg, ctx));
    }
}
