package pay;

import static org.junit.jupiter.api.Assertions.*;

import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;

class PayTest {
    static Db db;
    static Payments pay;
    static Settlement settle;

    @BeforeAll static void open() {
        db = new Db(System.getenv("TEST_DATABASE_URL"));
        pay = new Payments(db, "s".repeat(32).getBytes());
        settle = new Settlement(db);
    }
    @AfterAll static void close() { db.close(); }

    @BeforeEach void clean() {
        db.tx(t -> t.run("DROP TABLE IF EXISTS ledger,refunds,settlements,payments,merchants,recon_issues CASCADE"));
        Main.schema(db);
        db.tx(t -> t.run("INSERT INTO merchants(name,fee_bps,api_key_sha256) VALUES('one',200,?),('two',200,?)", Api.sha("k1"), Api.sha("k2")));
    }
    @AfterEach void adds_up() { Audit.run(db).forEach((k, v) -> assertEquals(0, v, k)); }

    static UUID paid(long m, String ref, long amount) {
        var p = pay.create(m, ref, amount, Payments.Method.UPI);
        pay.bankResult(p.id(), "b" + ref, amount, true);
        return p.id();
    }
    static long[] last(long m) {
        return db.tx(t -> t.one("SELECT payments,gross,fees,gst,refunds,payout,carried FROM settlements WHERE merchant_id=? ORDER BY cutoff DESC LIMIT 1",
            r -> new long[] {r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7)}, m));
    }
    static void settleAll() { var c = Instant.now().plusMillis(1); while (settle.settleNext(c)) { } }
    static int status(Runnable r) { return assertThrows(Problem.class, r::run).status; }

    @Test void fee_and_gst_are_rounded_to_the_paisa() {
        assertEquals(2, Payments.part(99, 200));
        assertEquals(0, Payments.part(24, 200));
        assertEquals(1, Payments.part(25, 200));
        assertThrows(ArithmeticException.class, () -> Payments.part(Long.MAX_VALUE, 200));
    }

    @Test void one_order_is_one_payment_even_together() throws Exception {
        var ids = java.util.concurrent.ConcurrentHashMap.<UUID>newKeySet();
        LoadTest.workers(20, () -> ids.add(pay.create(1, "same", 500, Payments.Method.UPI).id()));
        assertEquals(1, ids.size());
        assertEquals(409, status(() -> pay.create(1, "same", 501, Payments.Method.UPI)));
        assertNotEquals(ids.iterator().next(), pay.create(2, "same", 500, Payments.Method.UPI).id());
    }

    @Test void repeated_and_reordered_bank_notices() {
        var p = pay.create(1, "a", 10_000, Payments.Method.UPI).id();
        assertEquals(422, status(() -> pay.bankResult(p, "x", 9_999, true)));
        assertEquals(Payments.Status.SUCCESS, pay.bankResult(p, "x", 10_000, true));
        assertEquals(Payments.Status.SUCCESS, pay.bankResult(p, "x", 10_000, true));
        assertEquals(Payments.Status.SUCCESS, pay.bankResult(p, "x", 10_000, false));
        var got = pay.get(1, p);
        assertEquals(200, got.fee());
        assertEquals(36, got.gst());
        var q = pay.create(1, "b", 10_000, Payments.Method.UPI).id();
        assertEquals(409, status(() -> pay.bankResult(q, "x", 10_000, true)));
    }

    @Test void money_that_arrives_late_goes_back_to_the_customer() {
        var p = pay.create(1, "a", 10_000, Payments.Method.UPI).id();
        db.tx(t -> t.run("UPDATE payments SET expires_at=now()-interval '1 minute'"));
        assertEquals(1, pay.expire());
        pay.bankResult(p, "x", 10_000, true);
        var got = pay.get(1, p);
        assertEquals(10_000, got.refunded());
        assertEquals(0, got.fee());
        settleAll();
        assertEquals(0, last(1)[5]);
    }

    @Test void refunds() throws Exception {
        var p = paid(1, "a", 1_000);
        var done = new AtomicInteger();
        LoadTest.workers(10, () -> { try { pay.refund(1, p, UUID.randomUUID().toString(), 300); done.incrementAndGet(); } catch (Problem e) { assertEquals(422, e.status); } });
        assertEquals(3, done.get());
        pay.refund(1, p, "k", 100);
        assertEquals(1_000, pay.refund(1, p, "k", 100).refunded());
        assertEquals(409, status(() -> pay.refund(1, p, "k", 99)));
        assertEquals(404, status(() -> pay.refund(2, p, "z", 1)));
        assertEquals(400, status(() -> pay.refund(1, p, "z", -1)));
    }

    @Test void settlement_amounts_and_debt() {
        var a = paid(1, "a", 100_000);
        paid(1, "b", 50_000);
        settleAll();
        assertArrayEquals(new long[] {2, 150_000, 3_000, 540, 0, 146_460, 0}, last(1));
        pay.refund(1, a, "r", 100_000); // more than the next day's sales
        paid(1, "c", 50_000);
        settleAll();
        assertArrayEquals(new long[] {1, 50_000, 1_000, 180, 100_000, 0, -51_180}, last(1));
        paid(1, "d", 100_000);
        settleAll();
        assertArrayEquals(new long[] {1, 100_000, 2_000, 360, 0, 46_460, 0}, last(1));
    }

    @Test void many_workers_settle_once_even_when_some_die() throws Exception {
        db.tx(t -> t.run("INSERT INTO merchants(name,fee_bps) SELECT 'm',150 FROM generate_series(1,60)"));
        for (int m = 1; m <= 62; m++) for (int i = 0; i < 3; i++) paid(m, m + "-" + i, 1_000 + i);
        var cut = Instant.now().plusMillis(1);
        LoadTest.workers(8, () -> { do { LoadTest.crash(db); } while (settle.settleNext(cut)); });
        assertEquals(62L, (long) db.tx(t -> t.num("SELECT count(*) FROM settlements")));
        assertEquals(186L, (long) db.tx(t -> t.num("SELECT sum(payments) FROM settlements")));
    }

    @Test void reconciliation_finds_each_problem() {
        paid(1, "ok", 100); paid(1, "gone", 200); paid(1, "diff", 300); paid(1, "twice", 400);
        var got = new Reconciliation(db).run(new StringReader("bank_ref,amount\nbok,100\nbdiff,301\nbtwice,400\nbtwice,400\nnew,5\n"));
        assertEquals(Map.of("missing at bank", 1L, "different amount", 1L, "charged twice", 1L, "missing here", 1L), got);
    }

    @Test void http() throws Exception {
        var s = new Api(db, pay).start(0);
        try (var c = HttpClient.newHttpClient()) {
            var base = "http://localhost:" + s.getAddress().getPort() + "/v1/";
            record Call(HttpClient c, String base) {
                HttpResponse<String> go(String m, String path, String key, String body, String... h) throws Exception {
                    var b = HttpRequest.newBuilder(URI.create(base + path)).method(m, HttpRequest.BodyPublishers.ofString(body)).header("X-API-Key", key);
                    if (h.length > 0) b.headers(h);
                    return c.send(b.build(), HttpResponse.BodyHandlers.ofString());
                }
            }
            var x = new Call(c, base);
            var made = x.go("POST", "payments", "k1", "{\"order_ref\":\"h\",\"amount\":1000,\"method\":\"UPI\"}");
            assertEquals(200, made.statusCode(), made.body());
            var id = made.body().replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
            var note = "{\"payment_id\":\"" + id + "\",\"bank_ref\":\"r\",\"amount\":1000,\"result\":\"SUCCESS\"}";
            assertEquals(401, x.go("POST", "bank-results", "k1", note).statusCode());
            assertEquals(401, x.go("POST", "bank-results", "k1", note.replace("1000", "9000"), "X-Signature", pay.sign(note)).statusCode());
            assertEquals(200, x.go("POST", "bank-results", "", note, "X-Signature", pay.sign(note)).statusCode());
            assertTrue(x.go("GET", "payments/" + id, "k1", "").body().contains("SUCCESS"));
            assertEquals(404, x.go("GET", "payments/" + id, "k2", "").statusCode());
            assertEquals(404, x.go("GET", "payments/abc", "k1", "").statusCode());
            assertEquals(401, x.go("GET", "settlements", "bad", "").statusCode());
            assertEquals(200, x.go("POST", "payments/" + id + "/refunds", "k1", "{\"amount\":100}", "Idempotency-Key", "a").statusCode());
            for (var bad : new String[] {"{", "{}", "{\"order_ref\":\"z\",\"amount\":1.5,\"method\":\"UPI\"}", "{\"order_ref\":\"z\",\"amount\":10,\"method\":\"CASH\"}", "{\"order_ref\":\"z\",\"amount\":-1,\"method\":\"UPI\"}"})
                assertEquals(400, x.go("POST", "payments", "k1", bad).statusCode(), bad);
        } finally { s.stop(0); }
    }
}
