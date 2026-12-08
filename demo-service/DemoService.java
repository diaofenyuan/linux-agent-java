import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public class DemoService {
    public static void main(String[] args) {
        Path configPath = Path.of(args.length == 0 ? "application.properties" : args[0]).toAbsolutePath();
        try {
            int port = readPort(configPath);
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
            server.createContext("/", DemoService::handleRequest);
            server.start();
            System.out.println("Demo Web is running at http://127.0.0.1:" + port + "/health");
            System.out.println("Configuration: " + configPath);
            System.out.println("Press Ctrl+C to stop.");
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Could not start Demo Web: " + e.getMessage());
            System.exit(1);
        }
    }

    private static int readPort(Path configPath) throws IOException {
        Properties config = new Properties();
        try (var reader = Files.newBufferedReader(configPath, StandardCharsets.UTF_8)) {
            config.load(reader);
        }
        String value = config.getProperty("server.port", "").trim();
        try {
            int port = Integer.parseInt(value);
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // Report the same validation message for missing and malformed values.
        }
        throw new IllegalArgumentException("server.port must be an integer from 1 to 65535 in " + configPath);
    }

    private static void handleRequest(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"/health".equals(exchange.getRequestURI().getPath())) {
                respond(exchange, 404, "Not found\n");
                return;
            }
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow", "GET");
                respond(exchange, 405, "Method not allowed\n");
                return;
            }
            respond(exchange, 200, "OK\n");
        }
    }

    private static void respond(HttpExchange exchange, int status, String message) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] body = message.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }
}
