package org.telegramantibot.storage;

import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.stereotype.Component;

@Component
public class PgLease {
    private final DataSource dataSource;

    public PgLease(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public boolean run(int namespace, long id, Runnable work) {
        String sql = "select pg_try_advisory_xact_lock(?)";
        // Telegram chat IDs fit in 52 bits. Separate work types in the remaining bits.
        long key = ((long) namespace << 53) | (id & ((1L << 53) - 1));
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.prepareStatement(sql)) {
                statement.setLong(1, key);
                try (var result = statement.executeQuery()) {
                    if (result.next() && result.getBoolean(1)) {
                        work.run();
                        return true;
                    }
                    return false;
                }
            } finally {
                connection.rollback();
            }
        } catch (SQLException exception) {
            throw new UncategorizedSQLException("acquire worker lease", sql, exception);
        }
    }
}
