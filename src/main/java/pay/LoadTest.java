package pay;

import java.io.BufferedReader;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Payments with repeated requests and repeated, late and reordered bank notices, then settlement by several workers, then a check of every rupee. */
public final class LoadTest {
    public static void main(String[] a) throws Exception {
        int live = Integer.getInteger("live", 100_000), bulk = Integer.getInteger("bulk", 1_000_000), merchants = Integer.getInteger("merchants", 2_000);
        try (var db = new Db(System.getenv("TEST_DATABASE_URL"))) {
            db.tx(t -> t.run("DROP TABLE IF EXISTS ledger,refunds,settlements,payments,merchants,recon_issues CASCADE"));
            Main.schema(db);
            db.tx(t -> t.run("INSERT INTO merchants(name,fee_bps) SELECT 'm'||g, 100+g%100 FROM generate_series(1,?) g", merchants));
            var pay = new Payments(db, "x".repeat(32).getBytes());
            var next = new AtomicInteger();
            var repeats = new AtomicLong();
            var refunds = new AtomicLong();
            var ms = new long[live];
            long t0 = System.nanoTime();
            workers(16, () -> {
                var r = ThreadLocalRandom.current();
                for (int i; (i = next.getAndIncrement()) < live; ) {
                    long t = System.nanoTime(), m = 1 + i % merchants, amount = 100 + r.nextInt(1_000_000);
                    var p = pay.create(m, "o" + i, amount, Payments.Method.UPI);
                    if (i % 10 == 0) { if (!pay.create(m, "o" + i, amount, Payments.Method.UPI).id().equals(p.id())) throw new IllegalStateException("charged twice"); repeats.incrementAndGet(); }
                    if (i % 50 == 1) pay.bankResult(p.id(), null, amount, false);         // a failure notice first
                    var ref = "b" + p.id();
                    pay.bankResult(p.id(), ref, amount, true);
                    for (int k = r.nextInt(3); k > 0; k--) { pay.bankResult(p.id(), ref, amount, r.nextBoolean()); repeats.incrementAndGet(); }
                    ms[i] = System.nanoTime() - t;
                    if (i % 20 == 2) { pay.refund(m, p.id(), "r1", 1 + r.nextLong(amount - 1)); pay.refund(m, p.id(), "r2", 1); refunds.addAndGet(2); }
                }
            });
            double s = (System.nanoTime() - t0) / 1e9;
            Arrays.sort(ms);
            System.out.printf("payments %,d in %.1f s (%.0f/s), p99 %.1f ms, repeated messages %,d, refunds %,d%n", live, s, live / s, ms[live * 99 / 100] / 1e6, repeats.get(), refunds.get());

            // Add a large day of finished payments directly, then settle everything.
            db.tx(t -> t.run("""
                INSERT INTO payments(id,merchant_id,order_ref,amount,fee,gst,method,status,bank_ref,paid_at)
                SELECT id,m,'bulk'||g,amt,fee,(fee*1800+5000)/10000,'CARD','SUCCESS','b'||id,now()-interval '1 hour'
                FROM (SELECT g,gen_random_uuid() id,1+g%? m,1000+(g*7919)%900000 amt,((1000+(g*7919)%900000)*(100+(1+g%?)%100)+5000)/10000 fee FROM generate_series(1::bigint,?) g) x""", merchants, merchants, bulk));
            db.tx(t -> t.run("""
                INSERT INTO ledger(txn,account,merchant_id,amount) SELECT 'pay:'||p.id,a,merchant_id,CASE a WHEN 'bank' THEN amount WHEN 'fees' THEN -fee WHEN 'gst' THEN -gst ELSE fee+gst-amount END
                FROM payments p, unnest(ARRAY['bank','merchant','fees','gst']) a WHERE order_ref LIKE 'bulk%'"""));
            db.tx(t -> t.run("ANALYZE"));
            var cutoff = Instant.now();
            var settle = new Settlement(db);
            var died = new AtomicInteger();
            t0 = System.nanoTime();
            workers(8, () -> {
                for (boolean more = true; more; ) {
                    if (ThreadLocalRandom.current().nextInt(40) == 0) { crash(db); died.incrementAndGet(); }
                    more = settle.settleNext(cutoff);
                }
            });
            s = (System.nanoTime() - t0) / 1e9;
            long n = db.tx(t -> t.num("SELECT count(*) FROM settlements")), paid = db.tx(t -> t.num("SELECT sum(payments) FROM settlements"));
            System.out.printf("settled %,d payments for %,d merchants in %.1f s with 8 workers, %d abandoned attempts%n", paid, n, s, died.get());
            if (n != merchants || paid != (long) live + bulk) throw new IllegalStateException("settlement is wrong: " + n + " " + paid);

            // The bank file: remove 100 lines, change 50, repeat 25, add 40 we never saw.
            var out = new PipedWriter();
            var in = new BufferedReader(new PipedReader(out, 1 << 16));
            var ex = Executors.newSingleThreadExecutor();
            Future<?> w = ex.submit(() -> {
                try (out) {
                    out.write("bank_ref,amount\n");
                    var i = new int[1];
                    try (var c = db.pool.getConnection()) {
                        c.setAutoCommit(false);
                        var q = c.createStatement();
                        q.setFetchSize(5000);
                        for (var r = q.executeQuery("SELECT bank_ref,amount FROM payments WHERE status='SUCCESS'"); r.next(); ) {
                            int k = i[0]++;
                            if (k < 100) continue;
                            var line = r.getString(1) + "," + (r.getLong(2) + (k < 150 ? 1 : 0)) + "\n";
                            out.write(line);
                            if (k >= 150 && k < 175) out.write(line);
                        }
                        c.rollback();
                    }
                    for (int k = 0; k < 40; k++) out.write("unknown" + UUID.randomUUID() + ",500\n");
                }
                return null;
            });
            t0 = System.nanoTime();
            var issues = new Reconciliation(db).run(in);
            w.get();
            ex.shutdown();
            System.out.printf("reconciled a bank file of %,d lines in %.1f s: %s%n", live + bulk, (System.nanoTime() - t0) / 1e9, issues);
            if (!issues.toString().equals("{charged twice=25, different amount=50, missing at bank=100, missing here=40}")) throw new IllegalStateException("planted problems were not all found");
            boolean ok = true;
            for (var e : Audit.run(db).entrySet()) { System.out.printf("  %-46s %d%n", e.getKey(), e.getValue()); ok &= e.getValue() == 0; }
            if (!ok) throw new IllegalStateException("AUDIT FAILED");
            System.out.println("audit passed");
        }
    }

    /** A worker takes a merchant, marks its payments and dies before the end. */
    static void crash(Db db) {
        try {
            db.tx(t -> {
                var m = t.one("SELECT id FROM merchants ORDER BY settled_at,id LIMIT 1 FOR UPDATE SKIP LOCKED", r -> r.getLong(1));
                t.run("UPDATE payments SET settlement_id=-1 WHERE merchant_id=? AND settlement_id IS NULL AND status='SUCCESS'", m);
                throw new IllegalStateException("died");
            });
        } catch (IllegalStateException e) { if (!"died".equals(e.getMessage())) throw e; }
    }

    static void workers(int n, Runnable r) throws Exception {
        try (var ex = Executors.newFixedThreadPool(n)) {
            var all = new java.util.ArrayList<Future<?>>();
            for (int i = 0; i < n; i++) all.add(ex.submit(r));
            for (var f : all) f.get();
        }
    }
}
