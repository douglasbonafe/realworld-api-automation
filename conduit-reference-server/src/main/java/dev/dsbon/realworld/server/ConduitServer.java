package dev.dsbon.realworld.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Entry point and HTTP plumbing for the local Conduit reference server.
 *
 * <pre>
 *   java -jar conduit-reference-server/target/conduit-reference-server.jar [--port 3000] [--seed]
 * </pre>
 *
 * <p>The API is served under {@code /api}, matching the public sandbox, so the
 * test modules only ever change their base URL.
 *
 * <p>Every request runs under one lock. That makes the store trivially
 * consistent, and unlike the public sandbox each caller still gets its own
 * session: tokens are per user, not global.
 */
public final class ConduitServer {

  private static final String PREFIX = "/api";

  private final HttpServer http;
  private final ExecutorService executor;

  private ConduitServer(HttpServer http, ExecutorService executor) {
    this.http = http;
    this.executor = executor;
  }

  /** Starts a server on the given port (0 picks a free one). */
  public static ConduitServer start(String host, int port, boolean seed, boolean log)
      throws IOException {
    ObjectMapper json = new ObjectMapper();
    Store store = new Store();
    if (seed) {
      Seed.load(store, json);
    }
    ConduitApi api = new ConduitApi(store, json);
    Object lock = new Object();

    HttpServer http = HttpServer.create(new InetSocketAddress(host, port), 0);
    http.createContext(
        "/",
        exchange -> {
          try (exchange) {
            ConduitApi.Response response;
            String path = exchange.getRequestURI().getRawPath();
            if (!path.equals(PREFIX) && !path.startsWith(PREFIX + "/")) {
              response = api.handle(new ConduitApi.Request("GET", List.of("-"), Map.of(), null, null));
            } else {
              ConduitApi.Request request = toRequest(exchange, path);
              synchronized (lock) {
                response = api.handle(request);
              }
            }
            write(exchange, response, json);
            if (log) {
              System.out.printf(
                  "%s %s -> %d%n",
                  exchange.getRequestMethod(), exchange.getRequestURI(), response.status());
            }
          } catch (RuntimeException e) {
            e.printStackTrace();
          }
        });
    ExecutorService executor = Executors.newFixedThreadPool(8);
    http.setExecutor(executor);
    http.start();
    return new ConduitServer(http, executor);
  }

  public int port() {
    return http.getAddress().getPort();
  }

  public void stop() {
    http.stop(0);
    executor.shutdownNow();
  }

  public static void main(String[] args) throws IOException {
    List<String> argv = Arrays.asList(args);
    int port = Integer.parseInt(option(argv, "--port", System.getenv().getOrDefault("PORT", "3000")));
    String host = option(argv, "--host", "127.0.0.1");
    boolean seed = argv.contains("--seed");
    boolean quiet = argv.contains("--quiet");

    ConduitServer server = start(host, port, seed, !quiet);
    System.out.printf(
        "Conduit reference server listening on http://%s:%d%s (seed data: %s)%n",
        host, server.port(), PREFIX, seed ? "loaded" : "none");
    Runtime.getRuntime().addShutdownHook(new Thread(server::stop));
  }

  private static String option(List<String> argv, String name, String fallback) {
    int i = argv.indexOf(name);
    return i >= 0 && i + 1 < argv.size() ? argv.get(i + 1) : fallback;
  }

  private static ConduitApi.Request toRequest(HttpExchange exchange, String rawPath)
      throws IOException {
    List<String> segments = new ArrayList<>();
    for (String segment : rawPath.substring(PREFIX.length()).split("/")) {
      if (!segment.isEmpty()) {
        segments.add(URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8));
      }
    }
    String body;
    try (InputStream in = exchange.getRequestBody()) {
      body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    return new ConduitApi.Request(
        exchange.getRequestMethod(),
        segments,
        query(exchange.getRequestURI()),
        exchange.getRequestHeaders().getFirst("Authorization"),
        body);
  }

  private static Map<String, String> query(URI uri) {
    Map<String, String> query = new LinkedHashMap<>();
    String raw = uri.getRawQuery();
    if (raw == null || raw.isEmpty()) {
      return query;
    }
    for (String pair : raw.split("&")) {
      int eq = pair.indexOf('=');
      String key = eq < 0 ? pair : pair.substring(0, eq);
      String value = eq < 0 ? "" : pair.substring(eq + 1);
      query.put(
          URLDecoder.decode(key, StandardCharsets.UTF_8),
          URLDecoder.decode(value, StandardCharsets.UTF_8));
    }
    return query;
  }

  private static void write(HttpExchange exchange, ConduitApi.Response response, ObjectMapper json)
      throws IOException {
    JsonNode body = response.body();
    if (body == null) {
      exchange.sendResponseHeaders(response.status(), -1);
      return;
    }
    byte[] bytes = json.writeValueAsBytes(body);
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(response.status(), bytes.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(bytes);
    }
  }
}
