package io.configd.kms.aws;

import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.protocols.jsoncore.JsonNode;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * A {@code motoserver/moto} container provisioned the way the AWS KMS ITs need it, with moto's IAM enforcement
 * switched ON so credentials are actually checked:
 * <ol>
 *   <li>with authentication still off, boto3 inside the container creates an IAM user {@code configd} whose
 *       identity policy allows exactly {@code kms:Encrypt} and {@code kms:Decrypt}, an admin user (used only to
 *       rotate), two symmetric keys and an alias for the first;</li>
 *   <li>{@code POST /moto-api/reset-auth 0} then makes every later request authenticate: moto recomputes the
 *       SigV4 signature, rejects unknown access keys, and evaluates the caller's identity policy actions.</li>
 * </ol>
 * What moto does NOT check, so neither does this IT: key policies on Encrypt/Decrypt, the {@code Resource} of an
 * identity policy for KMS (it authorizes against {@code "*"}), and policy {@code Condition}s (it supplies no
 * condition values, so a statement with an EncryptionContext condition can never match there).
 */
final class MotoContainerFixture implements AutoCloseable {

    /** Pinned: the latest stable tag on Docker Hub when this was written (2026-11-23). */
    static final String IMAGE = "motoserver/moto:5.2.6";
    static final String REGION = "us-east-1";
    static final String ALIAS = "alias/configd-root";
    private static final int PORT = 5000;

    private static final String SETUP = String.join("\n",
            "import boto3, json",
            "kw = dict(endpoint_url='http://127.0.0.1:5000', region_name='" + REGION + "',",
            "          aws_access_key_id='setup', aws_secret_access_key='setup')",
            "iam = boto3.client('iam', **kw)",
            "kms = boto3.client('kms', **kw)",
            "def user(name, actions):",
            "    iam.create_user(UserName=name)",
            "    iam.put_user_policy(UserName=name, PolicyName='kms', PolicyDocument=json.dumps({",
            "        'Version': '2012-10-17',",
            "        'Statement': [{'Effect': 'Allow', 'Action': actions, 'Resource': '*'}]}))",
            "    k = iam.create_access_key(UserName=name)['AccessKey']",
            "    return [k['AccessKeyId'], k['SecretAccessKey']]",
            "out = {'configd': user('configd', ['kms:Encrypt', 'kms:Decrypt']),",
            "       'admin': user('kms-admin', ['kms:*'])}",
            "out['key'] = kms.create_key()['KeyMetadata']['Arn']",
            "out['other'] = kms.create_key()['KeyMetadata']['Arn']",
            "kms.create_alias(AliasName='" + ALIAS + "', TargetKeyId=out['key'])",
            "print(json.dumps(out))");

    private final GenericContainer<?> moto;
    private final Map<String, JsonNode> setup;

    private MotoContainerFixture(GenericContainer<?> moto, Map<String, JsonNode> setup) {
        this.moto = moto;
        this.setup = setup;
    }

    static MotoContainerFixture start() throws Exception {
        GenericContainer<?> moto = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withExposedPorts(PORT)
                .waitingFor(Wait.forHttp("/moto-api/").forStatusCode(200))
                .withStartupTimeout(Duration.ofMinutes(3));
        moto.start();
        try {
            Container.ExecResult r = moto.execInContainer("python3", "-c", SETUP);
            if (r.getExitCode() != 0) {
                throw new IllegalStateException("moto setup failed: " + r.getStderr());
            }
            Map<String, JsonNode> setup = JsonNode.parser().parse(r.getStdout().trim()).asObject();
            URI endpoint = endpointOf(moto);
            HttpResponse<String> reset = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(endpoint.resolve("/moto-api/reset-auth"))
                            .POST(HttpRequest.BodyPublishers.ofString("0")).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (reset.statusCode() != 200) {
                throw new IllegalStateException("could not enable moto IAM enforcement: HTTP " + reset.statusCode());
            }
            return new MotoContainerFixture(moto, setup);
        } catch (Exception e) {
            moto.stop();
            throw e;
        }
    }

    private static URI endpointOf(GenericContainer<?> moto) {
        return URI.create("http://" + moto.getHost() + ":" + moto.getMappedPort(PORT));
    }

    URI endpoint() {
        return endpointOf(moto);
    }

    String keyArn() {
        return setup.get("key").asString();
    }

    String otherKeyArn() {
        return setup.get("other").asString();
    }

    String accessKeyId() {
        return setup.get("configd").asArray().get(0).asString();
    }

    String secretKey() {
        return setup.get("configd").asArray().get(1).asString();
    }

    String adminSecretKey() {
        return setup.get("admin").asArray().get(1).asString();
    }

    /** On-demand rotation with the admin user, out of band from the provider under test. */
    void rotate() {
        try (KmsClient admin = KmsClient.builder()
                .region(Region.of(REGION))
                .endpointOverride(endpoint())
                .httpClient(UrlConnectionHttpClient.create())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                        setup.get("admin").asArray().get(0).asString(), adminSecretKey())))
                .build()) {
            admin.rotateKeyOnDemand(b -> b.keyId(keyArn()));
        }
    }

    @Override
    public void close() {
        moto.stop();
    }
}
