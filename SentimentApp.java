import com.sun.net.httpserver.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.lang.management.ManagementFactory;

public class SentimentApp {
    static final String[] LABELS = {
        "positive", "negative", "neutral"
    };

    static final String[][] TRAINING = {
        {"hello", "good great excellent",
         "i love this product", "happy wonderful amazing"},
        {"bad terrible awful",
         "i hate this product", "sad horrible disappointing", "this is awful", "this is bad", "this is a terrible experience"},
        {"today is wednesday", "this is a book",
         "the weather is normal", "ordinary day"}
    };

    static final AtomicLong requests = new AtomicLong();
    static final AtomicLong positive = new AtomicLong();
    static final AtomicLong negative = new AtomicLong();
    static final AtomicLong neutral = new AtomicLong();

    static String classify(String text) {
        String[] words = text.toLowerCase(Locale.ROOT)
            .split("[^a-z]+");

        Set<String> vocabulary = new HashSet<>();
        List<Map<String, Integer>> counts = new ArrayList<>();
        int[] totals = new int[3];

        for (int i = 0; i < 3; i++) {
            Map<String, Integer> map = new HashMap<>();

            for (String sample : TRAINING[i]) {
                for (String word : sample.split(" ")) {
                    vocabulary.add(word);
                    map.merge(word, 1, Integer::sum);
                    totals[i]++;
                }
            }

            counts.add(map);
        }

        double best = Double.NEGATIVE_INFINITY;
        String result = "neutral";
        boolean known = false;

        for (int i = 0; i < 3; i++) {
            double score = Math.log(1.0 / 3);

            for (String word : words) {
                if (!vocabulary.contains(word)) continue;
                known = true;

                score += Math.log(
                    (counts.get(i).getOrDefault(word, 0) + 1.0)
                    / (totals[i] + vocabulary.size())
                );
            }

            if (score > best) {
                best = score;
                result = LABELS[i];
            }
        }

        return known ? result : "neutral";
    }

    static void send(HttpExchange e, String body,
                     String type) throws java.io.IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        e.getResponseHeaders().set("Content-Type", type);
        e.sendResponseHeaders(200, data.length);
        e.getResponseBody().write(data);
        e.close();
    }

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(
            new InetSocketAddress(8080), 0);

        server.createContext("/api/sentiment", e -> {
            String text = "";
            String query = e.getRequestURI().getRawQuery();

            if (query != null) {
                for (String param : query.split("&")) {
                    if (param.startsWith("text=")) {
                        text = URLDecoder.decode(
                            param.substring(5),
                            StandardCharsets.UTF_8);
                    }
                }
            }

            String result = classify(text);
            requests.incrementAndGet();

            switch (result) {
                case "positive" -> positive.incrementAndGet();
                case "negative" -> negative.incrementAndGet();
                default -> neutral.incrementAndGet();
            }

            String pod = System.getenv()
                .getOrDefault("HOSTNAME", "local");

            e.getResponseHeaders().set("X-Pod-Name", pod);

            send(e, "{\"sentiment\":\"" + result + "\"}",
                "application/json");
        });

        server.createContext("/health", e ->
            send(e, "OK", "text/plain"));

        server.createContext("/actuator/prometheus", e -> {
            var heap = ManagementFactory.getMemoryMXBean()
                .getHeapMemoryUsage();

            String metrics =
                "# TYPE sentiment_requests_total counter\n" +
                "sentiment_requests_total " + requests.get() + "\n" +
                "# TYPE sentiment_predictions_total counter\n" +
                "sentiment_predictions_total{sentiment=\"positive\"} "
                    + positive.get() + "\n" +
                "sentiment_predictions_total{sentiment=\"negative\"} "
                    + negative.get() + "\n" +
                "sentiment_predictions_total{sentiment=\"neutral\"} "
                    + neutral.get() + "\n" +
                "# TYPE jvm_heap_used_bytes gauge\n" +
                "jvm_heap_used_bytes " + heap.getUsed() + "\n" +
                "# TYPE jvm_heap_max_bytes gauge\n" +
                "jvm_heap_max_bytes " + heap.getMax() + "\n";

            send(e, metrics, "text/plain; version=0.0.4");
        });

        server.start();
        System.out.println("Sentiment API started on port 8080");
    }
}
