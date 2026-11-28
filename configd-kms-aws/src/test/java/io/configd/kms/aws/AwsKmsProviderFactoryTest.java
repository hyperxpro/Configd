package io.configd.kms.aws;

import io.configd.common.config.ConfigException;
import io.configd.common.kms.KmsBootContext;
import io.configd.common.kms.KmsProvider;
import io.configd.common.kms.KmsProviderFactory;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AwsKmsProviderFactoryTest {

    private static final KmsBootContext CTX = new KmsBootContext("node-1");

    @Test
    void factoryAdvertisesAwsKmsType() {
        assertEquals("aws-kms", new AwsKmsProviderFactory().type());
    }

    @Test
    void discoveredViaServiceLoader() {
        Map<String, KmsProviderFactory> registry = KmsProviderFactory.discover();
        KmsProviderFactory factory = registry.get("aws-kms");
        assertNotNull(factory, "aws-kms must be discovered via META-INF/services when this module is present");
        assertInstanceOf(AwsKmsProviderFactory.class, factory);
    }

    @Test
    void createBuildsProviderFromValidConfigWithoutAnyIo() {
        // An endpoint nothing listens on: construction must not touch it (nor IMDS, nor STS).
        Map<String, String> m = Map.of(
                "configd.kms.aws.key.id", "alias/configd-root",
                "configd.kms.aws.region", "eu-west-1",
                "configd.kms.aws.endpoint", "http://127.0.0.1:1");
        KmsProvider provider = new AwsKmsProviderFactory().create(new MapConfig(m), CTX);
        assertInstanceOf(AwsKmsProvider.class, provider);
        assertEquals("aws-kms", provider.type());
        assertEquals("aws-kms:alias/configd-root#1", provider.currentKeyId().toString());
        provider.close();
    }

    @Test
    void createFailsLoudOnMissingRequiredConfig() {
        ConfigException ex = assertThrows(ConfigException.class,
                () -> new AwsKmsProviderFactory().create(new MapConfig(Map.of()), CTX));
        assertTrue(ex.getMessage().contains("configd.kms.aws"), ex.getMessage());
    }
}
