package pay;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class Main {
    static void schema(Db db) {
        try (var in = Main.class.getResourceAsStream("/schema.sql")) {
            var sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            db.tx(t -> { try (var s = t.c().createStatement()) { s.execute(sql); } return null; });
        } catch (java.io.IOException e) { throw new IllegalStateException(e); }
    }

    public static void main(String[] a) throws Exception {
        var secret = System.getenv("BANK_SECRET");
        if (secret == null || secret.length() < 32) throw new IllegalStateException("set BANK_SECRET to at least 32 characters");
        var db = new Db(System.getenv().getOrDefault("DATABASE_URL", "jdbc:postgresql://localhost/payments"));
        schema(db);
        var pay = new Payments(db, secret.getBytes(StandardCharsets.UTF_8));
        var settle = new Settlement(db);
        var timer = Executors.newScheduledThreadPool(1);
        timer.scheduleWithFixedDelay(() -> {
            try { // every copy of the service may run this: each merchant is settled once for each day
                while (pay.expire() > 0) { }
                var today = Instant.now().truncatedTo(ChronoUnit.DAYS);
                while (settle.settleNext(today)) { }
            } catch (RuntimeException e) { e.printStackTrace(); }
        }, 5, 60, TimeUnit.SECONDS);
        new Api(db, pay).start(Integer.parseInt(System.getenv().getOrDefault("PORT", "8080")));
        System.out.println("listening");
    }
}
