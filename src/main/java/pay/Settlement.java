package pay;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/** Pays each merchant once for each cutoff: payments minus fees, GST and refunds. */
public final class Settlement {
    private final Db db;
    public Settlement(Db db) { this.db = db; }

    /**
     * Settles one merchant in one transaction and returns false when nobody is left. Many workers can call this together.
     * settled_at moves only with the settlement, so a worker that dies leaves the merchant for the next one.
     */
    public boolean settleNext(Instant cutoff) {
        var cut = OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC);
        return db.tx(t -> {
            var m = t.one("SELECT id FROM merchants WHERE settled_at<? ORDER BY settled_at,id LIMIT 1 FOR UPDATE SKIP LOCKED", r -> r.getLong(1), cut);
            if (m == null) return false;
            long id = t.num("SELECT nextval('settlements_id_seq')");
            long[] p = t.one("""
                WITH x AS (UPDATE payments SET settlement_id=? WHERE merchant_id=? AND status='SUCCESS' AND settlement_id IS NULL AND paid_at<? RETURNING amount,fee,gst)
                SELECT count(*),coalesce(sum(amount),0),coalesce(sum(fee),0),coalesce(sum(gst),0) FROM x""",
                r -> new long[] {r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)}, id, m, cut);
            // A refund leaves only after its payment has been settled, so it is always taken from money we paid in.
            long back = t.num("""
                WITH x AS (UPDATE refunds r SET settlement_id=? FROM payments p WHERE p.id=r.payment_id AND p.merchant_id=? AND p.settlement_id IS NOT NULL
                  AND r.settlement_id IS NULL AND r.created_at<? RETURNING r.amount)
                SELECT coalesce(sum(amount),0) FROM x""", id, m, cut);
            // Refunds can be larger than new sales. Then nothing is paid, and the debt is taken from the next payout.
            var before = t.one("SELECT carried FROM settlements WHERE merchant_id=? ORDER BY cutoff DESC LIMIT 1", r -> r.getLong(1), m);
            long net = p[1] - p[2] - p[3] - back + (before == null ? 0 : before);
            t.run("INSERT INTO settlements(id,merchant_id,cutoff,payments,gross,fees,gst,refunds,payout,carried) VALUES(?,?,?,?,?,?,?,?,?,?)",
                id, m, cut, (int) p[0], p[1], p[2], p[3], back, Math.max(0, net), Math.min(0, net));
            if (net > 0) Payments.post(t, "payout:" + id, m, "merchant", net, "bank", -net);
            t.run("UPDATE merchants SET settled_at=? WHERE id=?", cut, m);
            return true;
        });
    }
}
