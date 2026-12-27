package learning.twitter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * The HTTP layer. It does three things only: pick the route, turn JSON into Java objects,
 * and turn results and errors back into JSON. No business rule is decided here.
 *
 * Routes:
 *   GET    /health
 *   POST   /users
 *   GET    /users/{id}
 *   PUT    /users/{id}/following/{otherId}      follow
 *   DELETE /users/{id}/following/{otherId}      unfollow
 *   POST   /users/{id}/tweets                   post (optional Idempotency-Key header)
 *   GET    /users/{id}/timeline?limit=&before=  home timeline
 */
final class Api {

    private static final int MAX_BODY_BYTES = 16 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final TwitterService service;
    private final Db db;
    private HttpServer server;

    Api(TwitterService service, Db db) {
        this.service = service;
        this.db = db;
    }

    /** What a route returns: a status code and a body. */
    private record Reply(int status, Object body) {}

    void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handle);
        // A small fixed pool: requests wait their turn instead of the JVM running out of threads.
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
    }

    void stop() {
        if (server != null) {
            server.stop(1);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        Reply reply;
        try {
            reply = route(exchange);
        } catch (Failure f) {
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (SQLException e) {
            // Full detail goes to our log; the caller only sees a safe summary.
            System.err.println("[api] database error: " + e.getMessage());
            Failure f = Failure.fromSql(e);
            reply = new Reply(f.status, new Models.ErrorBody(f.code, f.getMessage()));
        } catch (RuntimeException e) {
            e.printStackTrace();
            reply = new Reply(500, new Models.ErrorBody("INTERNAL_ERROR", "Something went wrong on our side."));
        }
        write(exchange, reply);
    }

    private Reply route(HttpExchange ex) throws IOException, SQLException {
        String method = ex.getRequestMethod();
        // "/users/1/timeline".split("/") gives ["", "users", "1", "timeline"], so real segments start at 1.
        String[] parts = ex.getRequestURI().getRawPath().split("/");
        int n = parts.length - 1;

        if (n == 1 && parts[1].equals("health")) {
            requireMethod(method, "GET");
            db.read(c -> c.createStatement().execute("SELECT 1"));
            return new Reply(200, Map.of("status", "ok"));
        }
        if (n == 1 && parts[1].equals("users")) {
            requireMethod(method, "POST");
            return new Reply(201, service.createUser(readJson(ex, Models.CreateUserRequest.class)));
        }
        if (n >= 2 && parts[1].equals("users")) {
            long userId = parseId(parts[2]);

            if (n == 2) {
                requireMethod(method, "GET");
                return new Reply(200, service.getUser(userId));
            }
            if (n == 4 && parts[3].equals("following")) {
                long otherId = parseId(parts[4]);
                return switch (method) {
                    case "PUT" -> new Reply(200, service.follow(userId, otherId));
                    case "DELETE" -> new Reply(200, service.unfollow(userId, otherId));
                    default -> throw new Failure(405, "METHOD_NOT_ALLOWED", "Use PUT or DELETE for this route");
                };
            }
            if (n == 3 && parts[3].equals("tweets")) {
                requireMethod(method, "POST");
                Models.TweetRequest request = readJson(ex, Models.TweetRequest.class);
                Models.PostResult result = service.postTweet(userId, request.body(),
                        ex.getRequestHeaders().getFirst("Idempotency-Key"));
                // 201 for a new tweet, 200 when an earlier request with the same key is being replayed.
                return new Reply(result.replayed() ? 200 : 201, result);
            }
            if (n == 3 && parts[3].equals("timeline")) {
                requireMethod(method, "GET");
                String query = ex.getRequestURI().getRawQuery();
                return new Reply(200, service.timeline(userId,
                        queryLong(query, "before"), queryInt(query, "limit")));
            }
        }
        throw Failure.notFound("NOT_FOUND", "No such route: " + method + " " + ex.getRequestURI().getPath());
    }

    private static void requireMethod(String actual, String expected) {
        if (!actual.equals(expected)) {
            throw new Failure(405, "METHOD_NOT_ALLOWED", "Use " + expected + " for this route");
        }
    }

    private static long parseId(String text) {
        try {
            long id = Long.parseLong(text);
            if (id < 1) {
                throw new NumberFormatException();
            }
            return id;
        } catch (NumberFormatException e) {
            throw Failure.badRequest("INVALID_ID", "Ids are positive whole numbers; got: " + text);
        }
    }

    // Tiny query-string readers. We only have two parameters, so a parsing library would be overkill.
    private static String queryValue(String query, String name) {
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }

    private static Long queryLong(String query, String name) {
        String v = queryValue(query, name);
        try {
            return v == null ? null : Long.valueOf(v);
        } catch (NumberFormatException e) {
            throw Failure.badRequest("INVALID_" + name.toUpperCase(), name + " must be a whole number");
        }
    }

    private static Integer queryInt(String query, String name) {
        String v = queryValue(query, name);
        try {
            return v == null ? null : Integer.valueOf(v);
        } catch (NumberFormatException e) {
            throw Failure.badRequest("INVALID_" + name.toUpperCase(), name + " must be a whole number");
        }
    }

    private static <T> T readJson(HttpExchange ex, Class<T> type) throws IOException {
        // Read one byte more than the limit so we can tell "exactly at the limit" from "too big".
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new Failure(413, "BODY_TOO_LARGE", "Request body is larger than " + MAX_BODY_BYTES + " bytes");
        }
        if (bytes.length == 0) {
            throw Failure.badRequest("EMPTY_BODY", "Send a JSON body");
        }
        try {
            return JSON.readValue(bytes, type);
        } catch (JsonProcessingException e) {
            // Unknown field names are rejected on purpose: a typo like "bodyy" should be an error, not ignored.
            throw Failure.badRequest("INVALID_JSON", "Could not read the JSON body: " + e.getOriginalMessage());
        }
    }

    private static void write(HttpExchange ex, Reply reply) throws IOException {
        byte[] payload = JSON.writeValueAsBytes(reply.body());
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(reply.status(), payload.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(payload);
        }
    }
}
