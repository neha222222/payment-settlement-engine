package pay;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Takes payments, hears from the bank, and gives refunds. */
public final class Payments {
    public enum Method { UPI, CARD, NETBANKING }
    public enum Status { PENDING, SUCCESS, FAILED, EXPIRED }
    public record Payment(UUID id, long merchant, String orderRef, long amount, long fee, long gst, long refunded, Method method, Status status, boolean settled) {}

    static final String COLS = "id,merchant_id,order_ref,amount,fee,gst,refunded,method,status,settlement_id";
    private final Db db;
    private final byte[] bankSecret;

    public Payments(Db db, byte[] bankSecret) { this.db = db; this.bankSecret = bankSecret; }

    static Payment row(ResultSet r) throws SQLException {
        return new Payment(r.getObject(1, UUID.class), r.getLong(2), r.getString(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7),
            Method.valueOf(r.getString(8)), Status.valueOf(r.getString(9)), r.getObject(10) != null);
    }

    /** Fee on the amount, rounded to the nearest paisa. The multiplication cannot overflow silently. */
    static long part(long amount, long bps) { return (Math.multiplyExact(amount, bps) + 5_000) / 10_000; }

    /** The same order reference always gives the same payment, so a repeated request cannot charge twice. */
    public Payment create(long merchant, String orderRef, long amount, Method method) {
        if (amount <= 0 || amount > 1_00_00_00_000L || orderRef == null || orderRef.isBlank() || method == null) throw new Problem(400, "amount, order_ref and method are required");
        return db.tx(t -> {
            var p = t.one("INSERT INTO payments(merchant_id,order_ref,amount,method) SELECT id,?,?,? FROM merchants WHERE id=? ON CONFLICT DO NOTHING RETURNING " + COLS,
                Payments::row, orderRef, amount, method.name(), merchant);
            if (p != null) return p;
            p = t.one("SELECT " + COLS + " FROM payments WHERE merchant_id=? AND order_ref=?", Payments::row, merchant, orderRef);
            if (p == null) throw new Problem(404, "no such merchant");
            if (p.amount() != amount || p.method() != method) throw new Problem(409, "order_ref was used for a different payment");
            return p;
        });
    }

    public Payment get(long merchant, UUID id) {
        var p = db.tx(t -> t.one("SELECT " + COLS + " FROM payments WHERE id=? AND merchant_id=?", Payments::row, id, merchant));
        if (p == null) throw new Problem(404, "no such payment");
        return p;
    }

    public String sign(String body) {
        try {
            var m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(bankSecret, "HmacSHA256"));
            return HexFormat.of().formatHex(m.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    public void verify(String body, String signature) {
        if (signature == null || !MessageDigest.isEqual(sign(body).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8)))
            throw new Problem(401, "wrong signature");
    }

    /**
     * The bank reports a result. Banks repeat notices and send them out of order, so:
     * a repeat changes nothing, a failure never undoes a success, and money that arrives after
     * the payment expired is accepted and refunded in full, because the customer has been charged.
     */
    public Status bankResult(UUID id, String bankRef, long amount, boolean success) {
        return db.tx(t -> {
            var p = t.one("SELECT " + COLS + " FROM payments WHERE id=? FOR UPDATE", Payments::row, id);
            if (p == null) throw new Problem(404, "no such payment");
            if (p.status() == Status.SUCCESS || (!success && p.status() != Status.PENDING)) return p.status();
            if (!success) { t.run("UPDATE payments SET status='FAILED' WHERE id=?", id); return Status.FAILED; }
            if (amount != p.amount()) throw new Problem(422, "the bank reported a different amount");
            if (bankRef == null || bankRef.isBlank()) throw new Problem(400, "bank_ref is required");
            if (t.num("SELECT count(*) FROM payments WHERE bank_ref=?", bankRef) > 0) throw new Problem(409, "bank_ref belongs to another payment");
            boolean late = p.status() != Status.PENDING;
            long bps = late ? 0 : t.num("SELECT fee_bps FROM merchants WHERE id=?", p.merchant());
            long fee = part(amount, bps), gst = part(fee, 1_800);
            t.run("UPDATE payments SET status='SUCCESS',bank_ref=?,fee=?,gst=?,paid_at=clock_timestamp() WHERE id=?", bankRef, fee, gst, id);
            post(t, "pay:" + id, p.merchant(), "bank", amount, "merchant", -(amount - fee - gst), "fees", -fee, "gst", -gst);
            if (late) refund(t, id, "late", amount);
            return Status.SUCCESS;
        });
    }

    public Payment refund(long merchant, UUID id, String key, long amount) {
        if (key == null || key.isBlank() || key.equals("late") || amount <= 0) throw new Problem(400, "key and amount are required");
        get(merchant, id);
        return db.tx(t -> refund(t, id, key, amount));
    }

    private static Payment refund(Db.Tx t, UUID id, String key, long amount) throws SQLException {
        var p = t.one("SELECT " + COLS + " FROM payments WHERE id=? FOR UPDATE", Payments::row, id);
        var before = t.one("SELECT amount FROM refunds WHERE payment_id=? AND key=?", r -> r.getLong(1), id, key);
        if (before != null) {
            if (before != amount) throw new Problem(409, "key was used for a different refund");
            return p;
        }
        if (p.status() != Status.SUCCESS) throw new Problem(409, "only a successful payment can be refunded");
        if (p.refunded() + amount > p.amount()) throw new Problem(422, "refund is more than what is left");
        long rid = t.one("INSERT INTO refunds(payment_id,key,amount) VALUES(?,?,?) RETURNING id", r -> r.getLong(1), id, key, amount);
        t.run("UPDATE payments SET refunded=refunded+? WHERE id=?", amount, id);
        post(t, "refund:" + rid, p.merchant(), "merchant", amount, "bank", -amount);
        return t.one("SELECT " + COLS + " FROM payments WHERE id=?", Payments::row, id);
    }

    public int expire() {
        return db.tx(t -> t.run("UPDATE payments SET status='EXPIRED' WHERE id IN (SELECT id FROM payments WHERE status='PENDING' AND expires_at<now() LIMIT 5000 FOR UPDATE SKIP LOCKED)"));
    }

    /** Positive amounts are money we hold or are owed, negative amounts are money we owe. */
    static void post(Db.Tx t, String txn, long merchant, Object... pairs) throws SQLException {
        long sum = 0;
        for (int i = 0; i < pairs.length; i += 2) {
            long a = (Long) pairs[i + 1];
            sum = Math.addExact(sum, a);
            if (a != 0) t.run("INSERT INTO ledger(txn,account,merchant_id,amount) VALUES(?,?,?,?)", txn, pairs[i], merchant, a);
        }
        if (sum != 0) throw new IllegalStateException(txn + " does not balance: " + sum);
    }
}
