package ru.tpu.cortex.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "cortex.gateway.discovery.kubernetes", havingValue = "true")
final class KubernetesOrderDiscovery {
    private static final Logger log = LoggerFactory.getLogger(KubernetesOrderDiscovery.class);
    private static final Path ACCOUNT = Path.of("/var/run/secrets/kubernetes.io/serviceaccount");

    private final OrderReplicaDirectory directory;
    private final JsonMapper json;
    private final String namespace;
    private final URI listUri;
    private final HttpClient http;
    private final Path token;
    private Thread worker;

    @Autowired
    KubernetesOrderDiscovery(OrderReplicaDirectory directory, JsonMapper json,
                             @Value("${cortex.gateway.discovery.namespace:cortex-apps}") String namespace)
            throws Exception {
        this(directory, json, namespace, URI.create("https://" + apiHost() + ":"
                        + System.getenv().getOrDefault("KUBERNETES_SERVICE_PORT_HTTPS", "443")),
                HttpClient.newBuilder().sslContext(clusterTrust()).connectTimeout(Duration.ofSeconds(3)).build(),
                ACCOUNT.resolve("token"));
    }

    KubernetesOrderDiscovery(OrderReplicaDirectory directory, JsonMapper json, String namespace,
                             URI api, HttpClient http, Path token) {
        if (!namespace.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?")) {
            throw new IllegalArgumentException("Invalid Kubernetes namespace");
        }
        this.directory = directory;
        this.json = json;
        this.namespace = namespace;
        this.http = http;
        this.token = token;
        listUri = api.resolve("/apis/discovery.k8s.io/v1/namespaces/" + namespace
                + "/endpointslices?labelSelector=kubernetes.io%2Fservice-name%3Dorder-service");
    }

    @PostConstruct
    void start() {
        directory.confirm(List.of());
        worker = Thread.ofVirtual().name("order-endpointslice-watch").start(this::run);
    }

    @PreDestroy
    void stop() {
        worker.interrupt();
    }

    private void run() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                listAndWatch();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException error) {
                log.warn("Order EndpointSlice observation interrupted: {}", error.getClass().getSimpleName());
                try {
                    Thread.sleep(500);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void listAndWatch() throws IOException, InterruptedException {
        var membership = new EndpointSliceMembership(namespace);
        var listed = http.send(request(listUri), HttpResponse.BodyHandlers.ofString());
        requireOk(listed.statusCode());
        var list = json.readTree(listed.body());
        String resourceVersion = EndpointSliceMembership.required(list.path("metadata"), "resourceVersion");
        if (!list.path("items").isArray() || !list.path("metadata").path("continue").asString("").isEmpty()) {
            throw new IOException("Expected complete EndpointSlice list");
        }
        list.path("items").forEach(membership::upsert);
        directory.confirm(membership.candidates());
        URI watch = URI.create(listUri + "&watch=true&allowWatchBookmarks=true&timeoutSeconds=10&resourceVersion="
                + URLEncoder.encode(resourceVersion, StandardCharsets.UTF_8));
        var response = http.send(request(watch), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body();
             var reader = new java.io.BufferedReader(new java.io.InputStreamReader(body, StandardCharsets.UTF_8))) {
            requireOk(response.statusCode());
            var deadline = CompletableFuture.runAsync(() -> {
                try {
                    body.close();
                } catch (IOException ignored) {
                    // The stream is also closed by the watch reader.
                }
            }, CompletableFuture.delayedExecutor(13, TimeUnit.SECONDS));
            try {
                String line;
                while (!Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
                    if (line.isBlank()) {
                        continue;
                    }
                    var event = json.readTree(line);
                    var object = event.path("object");
                    switch (event.path("type").asString("")) {
                        case "ADDED", "MODIFIED" -> membership.upsert(object);
                        case "DELETED" -> membership.remove(object);
                        case "BOOKMARK" -> { }
                        default -> throw new IOException("EndpointSlice watch requires relist");
                    }
                    directory.confirm(membership.candidates());
                }
            } finally {
                deadline.cancel(false);
            }
        }
    }

    private HttpRequest request(URI uri) throws IOException {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).header("Accept", "application/json")
                .header("Authorization", "Bearer " + Files.readString(token).strip()).GET().build();
    }

    private static void requireOk(int status) throws IOException {
        if (status != 200) {
            throw new IOException("Kubernetes API HTTP " + status);
        }
    }

    private static String apiHost() {
        String host = System.getenv("KUBERNETES_SERVICE_HOST");
        if (host == null) {
            throw new IllegalStateException("KUBERNETES_SERVICE_HOST is required for EndpointSlice discovery");
        }
        return host.contains(":") ? "[" + host + "]" : host;
    }

    private static SSLContext clusterTrust() throws Exception {
        var trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        try (var ca = Files.newInputStream(ACCOUNT.resolve("ca.crt"))) {
            var certificates = CertificateFactory.getInstance("X.509").generateCertificates(ca);
            int number = 0;
            for (var certificate : certificates) {
                trust.setCertificateEntry("cluster-ca-" + ++number, certificate);
            }
        }
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        var context = SSLContext.getInstance("TLS");
        context.init(null, factory.getTrustManagers(), null);
        return context;
    }
}
