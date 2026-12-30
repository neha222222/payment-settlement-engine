package pay;

import java.io.IOException;
import java.io.Reader;
import java.util.Map;
import java.util.TreeMap;
import org.postgresql.PGConnection;

/** Compares the bank's file for a day with our payments. The file is copied in as a stream, so its size does not matter. */
public final class Reconciliation {
    private final Db db;
    public Reconciliation(Db db) { this.db = db; }

    /** @param file lines of bank_ref,amount_in_paise with a header */
    public Map<String, Long> run(Reader file) {
        return db.tx(t -> {
            t.run("CREATE TEMP TABLE bank(bank_ref text, amount bigint) ON COMMIT DROP");
            try { t.c().unwrap(PGConnection.class).getCopyAPI().copyIn("COPY bank FROM STDIN WITH (FORMAT csv, HEADER true)", file); }
            catch (IOException e) { throw new IllegalStateException(e); }
            t.run("ANALYZE bank");
            t.run("DROP TABLE IF EXISTS recon_issues");
            t.run("""
                CREATE TABLE recon_issues AS
                SELECT coalesce(b.bank_ref,p.bank_ref) bank_ref, p.id payment_id, b.total bank_amount, p.amount our_amount,
                  CASE WHEN p.id IS NULL THEN 'missing here' WHEN b.bank_ref IS NULL THEN 'missing at bank'
                       WHEN b.n>1 THEN 'charged twice' ELSE 'different amount' END issue
                FROM (SELECT bank_ref, count(*) n, sum(amount) total FROM bank GROUP BY 1) b
                FULL JOIN (SELECT id,bank_ref,amount FROM payments WHERE status='SUCCESS') p USING(bank_ref)
                WHERE p.id IS NULL OR b.bank_ref IS NULL OR b.total<>p.amount""");
            var out = new TreeMap<String, Long>();
            t.list("SELECT issue,count(*) FROM recon_issues GROUP BY 1", r -> out.put(r.getString(1), r.getLong(2)));
            return out;
        });
    }
}
