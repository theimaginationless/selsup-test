import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

public class Main {
    public static void main(String[] args) {
//        ObjectMapper objectMapper = new ObjectMapper();
//        ExecutorService httpExecutorService = Executors.newVirtualThreadPerTaskExecutor();
//        HttpClient httpClient = HttpClient.newBuilder()
//                .executor(httpExecutorService)
//                .build();
//        DocumentService.Api api = new DocumentService.Api(httpExecutorService, objectMapper, httpClient);
        try (var api = new DocumentService.Api()) {
            DocumentService service = new DocumentService(api, TimeUnit.SECONDS, 3);
            IntStream.range(0, 100000000).forEach(_ -> {
                String response = null;
                try {
                    response = service.createDocument(
                            new DocumentService.Document("sdfsdfsdfsdffsd", "milk"),
                            "sign");
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
                System.out.println(response);
            });
        }
    }
}
