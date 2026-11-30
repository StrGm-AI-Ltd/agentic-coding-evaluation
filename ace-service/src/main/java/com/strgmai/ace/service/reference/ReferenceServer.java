package com.strgmai.ace.service.reference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Port of oracle/reference_server.py's entrypoint: the reference trading server on a plain JDK
 *  HttpServer (the Spring TradingController serves the same contract inside the app; this is the
 *  standalone twin used to CALIBRATE the black-box suite, with BUGS injection). */
public final class ReferenceServer {
    private static final Logger log = LoggerFactory.getLogger(ReferenceServer.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final TradingService svc;
    private HttpServer server;
    private ExecutorService executor;

    public ReferenceServer(TradingService svc) { this.svc = svc; }
    public ReferenceServer(java.util.Set<String> bugs) { this(new TradingService(bugs)); }
    public ReferenceServer() { this(new TradingService()); }

    public int start(final int port) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port == 0 ? 0 : port), 0);
        server.createContext("/", x -> {
            try { route(x); }
            catch (Exception e) {
                // this reference server calibrates the oracle's blackbox suite - a silently swallowed
                // failure here can mask a real calibration bug, not just a client hiccup
                log.warn("reference server: unhandled failure routing {} {}: {}", x.getRequestMethod(), x.getRequestURI(), e.toString());
                try { x.close(); } catch (Exception ignore) {}
            }
        });
        executor = Executors.newCachedThreadPool();   // cached: the pool is shut down explicitly in stop()
        server.setExecutor(executor);
        server.start();
        return server.getAddress().getPort();
    }

    public void stop() {
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();   // without this the pool waits out its 60s keep-alive before dying
    }

    private void route(final HttpExchange x) throws Exception {
        final String p = x.getRequestURI().getPath();
        final String q = x.getRequestURI().getQuery() == null ? "" : x.getRequestURI().getQuery();
        final var raw = new String(x.getRequestBody().readAllBytes(), UTF_8);
        final JsonNode body = raw.isBlank() ? JSON.createObjectNode() : JSON.readTree(raw);
        final String method = x.getRequestMethod();
        try {
            if (p.equals("/health")) { reply(x, 200, Map.of("status", "UP")); return; }
            final String[] parts = p.replaceAll("^/|/$", "").split("/");
            if (method.equals("GET") && parts[0].equals("prices") && parts.length == 2) {
                Map<String, Object> r = svc.price(parts[1]);
                reply(x, r == null ? 404 : 200, r == null ? Map.of("error", "unknown symbol") : r);
            } else if (method.equals("POST") && p.equals("/accounts")) {
                reply(x, 201, svc.createAccount(body.path("currency").asText(null)));
            } else if (method.equals("GET") && parts[0].equals("accounts") && parts.length >= 2) {
                final Map<String, Object> a = svc.account(parts[1]);
                if (a == null) { reply(x, 404, Map.of("error", "no account")); return; }
                if (parts.length == 2) { reply(x, 200, a); return; }
                if (parts[2].equals("holdings")) {
                    final String asOf = param(q, "asOf");
                    final Instant as = asOf == null ? null : parseAsOf(asOf);
                    reply(x, 200, svc.holdings(parts[1], as));
                } else {
                    // without this reply() is never called and the client hangs until timeout
                    reply(x, 404, Map.of("error", "not found"));
                }
            } else if (method.equals("POST") && parts.length == 3 && parts[2].equals("deposits")) {
                final Map<String, Object> r = svc.deposit(parts[1], body.path("amount").asText("0"));
                if (r == null) reply(x, 404, Map.of("error", "no account"));
                else if (r.containsKey("error")) reply(x, 400, r);
                else reply(x, 200, r);
            } else if (method.equals("POST") && p.equals("/orders")) {
                TradingService.OrderOutcome o = svc.order(body.path("accountId").asText(null), body.path("symbol").asText(null),
                        body.path("side").asText(null), body.path("quantity").asText("0"), body.path("limitPrice").asText("0"),
                        x.getRequestHeaders().getFirst("Idempotency-Key"));
                reply(x, o.status(), o.body());
            } else if (method.equals("GET") && parts[0].equals("orders") && parts.length == 2) {
                final Map<String, Object> o = svc.order(parts[1]);
                reply(x, o == null ? 404 : 200, o == null ? Map.of("error", "no order") : o);
            } else if (method.equals("POST") && parts.length == 3 && parts[2].equals("cancel")) {
                final TradingService.CancelOutcome c = svc.cancel(parts[1]);
                reply(x, c.status(), c.body());
            } else reply(x, 404, Map.of("error", "not found"));
        } catch (IllegalArgumentException e) {
            reply(x, 400, Map.of("error", "bad request"));
        }
    }

    private static String param(final String query, final String name) {
        // URL-decode: getQuery() is still percent-encoded, so asOf=2024-01-15T10%3A30%3A00Z would fail Instant.parse
        for (String kv : query.split("&")) if (kv.startsWith(name + "=")) return URLDecoder.decode(kv.substring(name.length() + 1), UTF_8);
        return null;
    }

    /** AsOf.parse() throws DateTimeParseException (a RuntimeException, NOT an IllegalArgumentException),
     *  which would bypass the 400 catch and leave the client with a connection reset. */
    private static Instant parseAsOf(final String s) {
        try { return AsOf.parse(s); }
        catch (java.time.format.DateTimeParseException e) { throw new IllegalArgumentException("bad asOf: " + s); }
    }

    private static void reply(
            final HttpExchange x,
            final int status,
            final Object body
    ) throws Exception {
        final byte[] out = body == null ? new byte[0] : JSON.writeValueAsBytes(body);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
        try (OutputStream os = x.getResponseBody()) { os.write(out); os.flush(); }
    }
}
