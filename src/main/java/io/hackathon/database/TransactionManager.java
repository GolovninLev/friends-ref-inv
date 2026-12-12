package io.hackathon.database;

import io.hackathon.common.exception.DatabaseException;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

public class TransactionManager {

    private final DataSource dataSource;

    public TransactionManager(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public <T> T execute(TransactionCallback<T> callback) {
        try (Connection connection = dataSource.getConnection()) {

            connection.setAutoCommit(false);

            try {
                T result = callback.execute(connection);

                connection.commit();

                return result;

            } catch (SQLException | RuntimeException | Error exception) {

                rollback(connection, exception);

                if (exception instanceof SQLException sqlException) {
                    throw new DatabaseException(
                            "Database transaction failed",
                            sqlException
                    );
                }

                throw exception;
            }

        } catch (SQLException exception) {
            throw new DatabaseException(
                    "Failed to execute database transaction",
                    exception
            );
        }
    }

    private void rollback(
            Connection connection,
            Throwable originalException
    ) {
        try {
            connection.rollback();
        } catch (SQLException rollbackException) {
            originalException.addSuppressed(rollbackException);
        }
    }

    @FunctionalInterface
    public interface TransactionCallback<T> {

        T execute(Connection connection) throws SQLException;
    }
}
