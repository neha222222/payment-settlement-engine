package pay;

import java.util.LinkedHashMap;
import java.util.Map;

/** Looks for money that does not add up. Every number should be zero. */
public final class Audit {
    private Audit() {}
    public static Map<String, Long> run(Db db) {
        var q = new LinkedHashMap<String, String>();
        q.put("ledger movements that do not balance", "SELECT count(*) FROM (SELECT txn FROM ledger GROUP BY txn HAVING sum(amount)<>0) x");
        q.put("successful payments missing from the ledger", "SELECT count(*) FROM payments p WHERE status='SUCCESS' AND NOT EXISTS(SELECT 1 FROM ledger WHERE txn='pay:'||p.id AND account='bank' AND amount=p.amount)");
        q.put("settlements that differ from their payments", """
            SELECT count(*) FROM settlements s LEFT JOIN (SELECT settlement_id id,count(*) n,sum(amount) a,sum(fee) f,sum(gst) g FROM payments GROUP BY 1) p USING(id)
            WHERE s.payments<>coalesce(p.n,0) OR s.gross<>coalesce(p.a,0) OR s.fees<>coalesce(p.f,0) OR s.gst<>coalesce(p.g,0)""");
        q.put("settlements that differ from their refunds", "SELECT count(*) FROM settlements s LEFT JOIN (SELECT settlement_id id,sum(amount) a FROM refunds GROUP BY 1) r USING(id) WHERE s.refunds<>coalesce(r.a,0)");
        q.put("merchants whose balance is wrong", """
            SELECT count(*) FROM merchants m
            LEFT JOIN (SELECT merchant_id id,-sum(amount) owed FROM ledger WHERE account='merchant' GROUP BY 1) l USING(id)
            LEFT JOIN (SELECT DISTINCT ON (merchant_id) merchant_id id,carried FROM settlements ORDER BY merchant_id,cutoff DESC) s USING(id)
            LEFT JOIN (SELECT merchant_id id,sum(amount-fee-gst) open FROM payments WHERE status='SUCCESS' AND settlement_id IS NULL GROUP BY 1) p USING(id)
            LEFT JOIN (SELECT p.merchant_id id,sum(r.amount) back FROM refunds r JOIN payments p ON p.id=r.payment_id WHERE r.settlement_id IS NULL GROUP BY 1) r USING(id)
            WHERE coalesce(owed,0)<>coalesce(carried,0)+coalesce(open,0)-coalesce(back,0)""");
        q.put("payments with refunds that do not match", "SELECT count(*) FROM payments p LEFT JOIN (SELECT payment_id id,sum(amount) a FROM refunds GROUP BY 1) r USING(id) WHERE p.refunded<>coalesce(r.a,0)");
        return db.tx(t -> { var out = new LinkedHashMap<String, Long>(); for (var e : q.entrySet()) out.put(e.getKey(), t.num(e.getValue())); return out; });
    }
}
