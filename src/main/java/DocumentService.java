import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

public class DocumentService {
    private final Api api;
    private final TokenBucket tokenBucket;

    public DocumentService(Api api,
                           TimeUnit timeUnit,
                           int requestLimit) {
        this.api = api;
        this.tokenBucket = new TokenBucket(requestLimit, timeUnit.toNanos(1), 1000);
    }

    public String createDocument(Document document, String signature) throws InterruptedException {
        return tokenBucket.withTokenBackoff(document, signature, api::createDocument);
    }

    public record Document(String productDocument,
                           String productGroup
    ) { }

    public static class Api implements AutoCloseable {
        private static final String HOST = "http://localhost:8080";
        private final ExecutorService httpExecutorService;
        private final ObjectMapper objectMapper;
        private final HttpClient client;
        private String token = "someToken";
        private final boolean ownsResources;

        public Api(ExecutorService httpExecutorService,
                   ObjectMapper objectMapper,
                   HttpClient httpClient) {
            this.httpExecutorService = httpExecutorService;
            this.objectMapper = objectMapper;
            this.client = httpClient;
            this.ownsResources = false;
        }

        public Api() {
            this.httpExecutorService = Executors.newVirtualThreadPerTaskExecutor();
            this.objectMapper = new ObjectMapper();
            this.client = HttpClient.newBuilder()
                    .executor(httpExecutorService)
                    .build();
            this.ownsResources = true;
        }

        public String createDocument(Document document, String signature) {
            String productGroup = document.productGroup;
            Map<String, String> queryParams = Map.of("pg", productGroup);
            String url = getUrl(ApiVersion.API_V3, Endpoint.CREATE_RF_DOCUMENT, queryParams);
            CreateDocumentRequest request = new CreateDocumentRequest(
                    DocumentFormat.MANUAL,
                    document.productDocument,
                    document.productGroup,
                    signature,
                    Type.LP_INTRODUCE_GOODS.name()
            );
            try {
                String body = objectMapper.writeValueAsString(request);
                return sendRequest(client, token, url, body)
                        .map(HttpResponse::body)
                        .orElse(null);
            } catch (JsonProcessingException e) {
                System.out.println(e);
                return null;
            }
        }

        private Optional<HttpResponse<String>> sendRequest(HttpClient client,
                                                           String token,
                                                           String url,
                                                           String body) {
            var httpRequest = HttpRequest.newBuilder(URI.create(url))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> httpResponse = null;
            try {
                httpResponse = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            } catch (IOException | InterruptedException e) {
                System.out.println(e);
            }
            return Optional.ofNullable(httpResponse);
        }

        private String getUrl(ApiVersion apiVersion,
                              Endpoint endpoint,
                              Map<String, String> queryParams) {
            String url = HOST + apiVersion.value + endpoint.value;
            if (queryParams == null || queryParams.isEmpty()) {
                return url;
            }

            String queryPart = queryParams.entrySet().stream()
                    .map(e -> {
                        String param = URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8);
                        String value = URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8);
                        return param + "=" + value;
                    })
                    .collect(Collectors.joining("&"));
            return url + "?" + queryPart;
        }

        private record CreateDocumentRequest(
            @JsonProperty("document_format") DocumentFormat documentFormat,
            @JsonProperty("product_document") String productDocument,
            @JsonProperty("product_group") String product_group,
            @JsonProperty("signature") String signature,
            @JsonProperty("type") String type
        ) { }

        private enum Type {
            LP_INTRODUCE_GOODS
        }

        public enum ApiVersion {
            API_V3("/api/v3/");

            public final String value;

            ApiVersion(String value) {
                this.value = value;
            }
        }


        public enum Endpoint {
            CREATE_RF_DOCUMENT("lk/documents/create");

            public final String value;

            Endpoint(String value) {
                this.value = value;
            }
        }

        public enum DocumentFormat {
            MANUAL
        }

        @Override
        public void close() {
            if (!ownsResources) return;

            httpExecutorService.shutdown();
            client.close();
        }
    }

    public static class TokenBucket {
        private final int capacity;
        private final long refillNano;
        private final AtomicInteger tokens;
        private final AtomicLong lastRefillNano;
        private final long maxBackoff;
        private final long initialBackoff;
        private final long maxTimeoutNano;
        private final long catchTokenMaxBackoff;
        private final long catchTokenInitialBackoff;

        public TokenBucket(int capacity,
                           long refillNano,
                           long initialBackoff,
                           long maxBackoff,
                           long timeoutMultiplier) {
            this.capacity = capacity;
            this.refillNano = refillNano;
            this.tokens = new AtomicInteger(capacity);
            this.lastRefillNano= new AtomicLong(System.nanoTime());
            this.initialBackoff = initialBackoff;
            this.maxBackoff = maxBackoff;
            this.maxTimeoutNano = refillNano * timeoutMultiplier;
            this.catchTokenInitialBackoff = 100;
            this.catchTokenMaxBackoff = 1_000_000;
        }

        public TokenBucket(int capacity, long refillNano, long initialBackoff) {
            this(capacity, refillNano, initialBackoff, refillNano, 2);
        }

        private void refill() {
            long last = lastRefillNano.get();
            long now = System.nanoTime();
            long delta = now - last;
            if (delta < refillNano) return;

            if (lastRefillNano.compareAndSet(last, now)) {
                tokens.set(capacity);
            }
        }

        public boolean catchToken() {
            refill();
            long backoff = catchTokenInitialBackoff;
            while (true) {
                int current = tokens.get();
                if (current <= 0) return false;
                if (tokens.compareAndSet(current, current - 1)) {
                    return true;
                }

                long sleepTime = Math.min(backoff, catchTokenMaxBackoff);
                LockSupport.parkNanos(sleepTime);
                backoff = Math.min(backoff * 2, catchTokenMaxBackoff);
            }
        }

        public <D, S, R> R withToken(D document,
                                     S signature,
                                     BiFunction<D, S, R> call) throws NoTokenException {
            if (catchToken()) {
                return call.apply(document, signature);
            }

            throw new NoTokenException();
        }

        public <D, S, R> R withTokenBackoff(D document,
                                            S signature,
                                            BiFunction<D, S, R> call) throws InterruptedException {
            return withTokenBackoff(document, signature, call, maxTimeoutNano);
        }

        public <D, S, R> R withTokenBackoff(D document,
                                            S signature,
                                            BiFunction<D, S, R> call,
                                            long maxTimeoutNano) throws InterruptedException {
            long start = System.nanoTime();
            long backoff = initialBackoff;
            while (true) {
                try {
                    return withToken(document, signature, call);
                } catch (NoTokenException e) {
                    long delta = System.nanoTime() - start;
                    if (delta > maxTimeoutNano) throw new InterruptedException("Timed out!");
                    long sleepTime = Math.min(backoff, maxTimeoutNano - delta);
                    LockSupport.parkNanos(sleepTime);
                    backoff = Math.min(backoff * 2, maxBackoff);
                }
            }
        }

        public static class NoTokenException extends Exception { }
    }
}
