package pay;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Thin JDBC helper. Every value is a bound parameter. */
public final class Db implements AutoCloseable {
    public interface Row<T> { T map(ResultSet r) throws SQLException; }
    public interface Work<T> { T run(Tx tx) throws SQLException; }
    final HikariDataSource pool;

    public Db(String url) {
        var c = new HikariConfig();
        c.setJdbcUrl(url);
        c.setMaximumPoolSize(16);
        pool = new HikariDataSource(c);
    }

    public <T> T tx(Work<T> work) {
        try (var c = pool.getConnection()) {
            c.setAutoCommit(false);
            try { T out = work.run(new Tx(c)); c.commit(); return out; }
            catch (Throwable e) { c.rollback(); throw e; }
        } catch (SQLException e) { throw new IllegalStateException(e); }
    }

    @Override public void close() { pool.close(); }

    public record Tx(Connection c) {
        public <T> List<T> list(String sql, Row<T> row, Object... args) throws SQLException {
            try (var s = bind(sql, args); var r = s.executeQuery()) {
                var out = new ArrayList<T>();
                while (r.next()) out.add(row.map(r));
                return out;
            }
        }
        public <T> T one(String sql, Row<T> row, Object... args) throws SQLException { var l = list(sql, row, args); return l.isEmpty() ? null : l.get(0); }
        public long num(String sql, Object... args) throws SQLException { return one(sql, r -> r.getLong(1), args); }
        public int run(String sql, Object... args) throws SQLException { try (var s = bind(sql, args)) { return s.executeUpdate(); } }
        private PreparedStatement bind(String sql, Object... args) throws SQLException {
            var s = c.prepareStatement(sql);
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            return s;
        }
    }
}
