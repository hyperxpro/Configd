package io.configd.kms.azure;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * An in-process Entra ID token endpoint for the workload-identity flow: {@code POST /<tenant>/oauth2/v2.0/token}
 * with a client assertion. It issues {@link #accessToken} only for the expected tenant, client id and assertion,
 * and answers {@code invalid_client} otherwise, like Entra does for a federated credential it does not trust.
 * Everything else it is asked for is recorded and answered 404.
 */
final class FakeEntra implements AutoCloseable {

    private final HttpsServer server;
    private final String tenant;
    private final String clientId;
    private final String assertion;
    private final String accessToken;
    private final AtomicInteger issued = new AtomicInteger();
    private final AtomicInteger rejected = new AtomicInteger();
    private final List<String> requests = new CopyOnWriteArrayList<>();

    FakeEntra(String tenant, String clientId, String assertion, String accessToken) throws IOException {
        this.tenant = tenant;
        this.clientId = clientId;
        this.assertion = assertion;
        this.accessToken = accessToken;
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(TestTls.get().server));
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    /** A JWT-shaped assertion, built at run time so no token-shaped literal sits in the source tree. */
    static String fakeJwt(String subject) {
        Base64.Encoder b = Base64.getUrlEncoder().withoutPadding();
        String header = b.encodeToString("{\"alg\":\"RS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        long exp = System.currentTimeMillis() / 1000 + 3600;
        String claims = b.encodeToString(("{\"sub\":\"" + subject + "\",\"aud\":\"api://AzureADTokenExchange\","
                + "\"exp\":" + exp + "}").getBytes(StandardCharsets.UTF_8));
        return header + "." + claims + "." + b.encodeToString(subject.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code https://127.0.0.1:<port>/}, the AZURE_AUTHORITY_HOST to configure. */
    URI authorityHost() {
        return URI.create("https://127.0.0.1:" + server.getAddress().getPort() + "/");
    }

    int issued() {
        return issued.get();
    }

    int rejected() {
        return rejected.get();
    }

    List<String> requests() {
        return List.copyOf(requests);
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            requests.add(ex.getRequestMethod() + " " + path);
            byte[] raw = ex.getRequestBody().readAllBytes();
            if (!ex.getRequestMethod().equals("POST") || !path.equals("/" + tenant + "/oauth2/v2.0/token")) {
                send(ex, 404, "{\"error\":\"not_found\"}");
                return;
            }
            Map<String, String> form = new HashMap<>();
            for (String kv : new String(raw, StandardCharsets.UTF_8).split("&")) {
                int eq = kv.indexOf('=');
                if (eq > 0) {
                    form.put(URLDecoder.decode(kv.substring(0, eq), StandardCharsets.UTF_8),
                            URLDecoder.decode(kv.substring(eq + 1), StandardCharsets.UTF_8));
                }
            }
            if (!clientId.equals(form.get("client_id")) || !assertion.equals(form.get("client_assertion"))) {
                rejected.incrementAndGet();
                send(ex, 401, "{\"error\":\"invalid_client\",\"error_description\":\"AADSTS700213: No matching"
                        + " federated identity record found for presented assertion.\",\"error_codes\":[700213]}");
                return;
            }
            issued.incrementAndGet();
            send(ex, 200, "{\"token_type\":\"Bearer\",\"expires_in\":3600,\"ext_expires_in\":3600,"
                    + "\"access_token\":\"" + accessToken + "\"}");
        }
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
