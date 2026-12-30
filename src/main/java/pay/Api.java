package pay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;

/** HTTP on the JDK's own server, with one virtual thread for each request. */
public final class Api {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Db db;
    private final Payments pay;

    public Api(Db db, Payments pay) { this.db = db; this.pay = pay; }

    public HttpServer start(int port) throws IOException {
        var s = HttpServer.create(new InetSocketAddress(port), 0);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/", this::handle);
        s.start();
        return s;
    }

    static String sha(String v) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(v.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    private void handle(HttpExchange x) throws IOException {
        int code = 200;
        Object out;
        try { out = route(x); }
        catch (Problem e) { code = e.status; out = Map.of("error", e.getMessage()); }
        catch (JsonProcessingException e) { code = 400; out = Map.of("error", "body is not valid"); }
        catch (RuntimeException e) { e.printStackTrace(); code = 500; out = Map.of("error", "internal error"); }
        var b = JSON.writeValueAsBytes(out);
        x.getResponseHeaders().set("Content-Type", "application/json");
        x.sendResponseHeaders(code, b.length);
        try (var o = x.getResponseBody()) { o.write(b); }
    }

    private Object route(HttpExchange x) throws IOException {
        var raw = x.getRequestBody().readNBytes(16_385);
        if (raw.length > 16_384) throw new Problem(413, "request is too large");
        var body = new String(raw, StandardCharsets.UTF_8);
        var path = x.getRequestURI().getPath().split("/");
        var route = x.getRequestMethod() + " " + (path.length > 2 ? path[2] : "") + (path.length > 4 ? "/" + path[4] : path.length > 3 ? "/id" : "");
        if (route.equals("POST bank-results")) {
            pay.verify(body, x.getRequestHeaders().getFirst("X-Signature"));
            var j = JSON.readTree(body);
            return Map.of("status", pay.bankResult(id(j.path("payment_id").asText()), j.path("bank_ref").asText(null), whole(j, "amount"), "SUCCESS".equals(j.path("result").asText())));
        }
        var key = x.getRequestHeaders().getFirst("X-API-Key");
        Long me = key == null ? null : db.tx(t -> t.one("SELECT id FROM merchants WHERE api_key_sha256=?", r -> r.getLong(1), sha(key)));
        if (me == null) throw new Problem(401, "wrong API key");
        return switch (route) {
            case "POST payments" -> { var j = JSON.readTree(body); yield view(pay.create(me, j.path("order_ref").asText(null), whole(j, "amount"), method(j.path("method").asText()))); }
            case "GET payments/id" -> view(pay.get(me, id(path[3])));
            case "POST payments/refunds" -> { var j = JSON.readTree(body); yield view(pay.refund(me, id(path[3]), x.getRequestHeaders().getFirst("Idempotency-Key"), whole(j, "amount"))); }
            case "GET settlements" -> db.tx(t -> t.list("SELECT id,cutoff,payments,gross,fees,gst,refunds,payout,carried FROM settlements WHERE merchant_id=? ORDER BY cutoff DESC LIMIT 60",
                r -> Map.of("id", r.getLong(1), "cutoff", r.getString(2), "payments", r.getInt(3), "gross", r.getLong(4), "fees", r.getLong(5), "gst", r.getLong(6), "refunds", r.getLong(7), "payout", r.getLong(8), "carried", r.getLong(9)), me));
            default -> throw new Problem(404, "not found");
        };
    }

    private static Map<String, Object> view(Payments.Payment p) {
        return Map.of("id", p.id(), "order_ref", p.orderRef(), "amount", p.amount(), "fee", p.fee(), "gst", p.gst(), "refunded", p.refunded(), "method", p.method(), "status", p.status(), "settled", p.settled());
    }
    private static UUID id(String s) { try { return UUID.fromString(s); } catch (IllegalArgumentException e) { throw new Problem(404, "no such payment"); } }
    private static Payments.Method method(String s) { try { return Payments.Method.valueOf(s); } catch (IllegalArgumentException e) { throw new Problem(400, "method must be one of " + List.of(Payments.Method.values())); } }
    private static long whole(JsonNode j, String f) { var n = j.path(f); if (!n.isIntegralNumber() || !n.canConvertToLong()) throw new Problem(400, f + " must be a whole number of paise"); return n.asLong(); }
}
