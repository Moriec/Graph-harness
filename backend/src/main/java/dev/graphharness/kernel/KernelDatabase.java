package dev.graphharness.kernel;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.sqlite.SQLiteConfig;

final class KernelDatabase {
    private final String url;

    KernelDatabase(Path path) {
        Path database = path.toAbsolutePath().normalize();
        url = "jdbc:sqlite:" + database;
        try {
            Files.createDirectories(database.getParent());
            try (var connection = connect(true); var sql = connection.createStatement();
                 var mode = sql.executeQuery("PRAGMA journal_mode=WAL")) {
                if (!mode.next() || !"wal".equals(mode.getString(1))) {
                    throw new SQLException("SQLite WAL mode is unavailable");
                }
            }
            write(connection -> {
                try (var sql = connection.createStatement(); var version = sql.executeQuery("PRAGMA user_version")) {
                    int current = version.getInt(1);
                    if (current == 0) {
                        migrateV1(connection);
                    } else if (current != 1) {
                        throw new SQLException("Unsupported kernel schema version: " + current);
                    }
                }
                return null;
            });
        } catch (IOException | SQLException exception) {
            throw KernelProblem.unavailable("Could not initialize kernel storage", exception);
        }
    }

    <T> T read(Operation<T> operation) {
        return transaction(false, operation);
    }

    <T> T write(Operation<T> operation) {
        return transaction(true, operation);
    }

    private <T> T transaction(boolean immediate, Operation<T> operation) {
        try (var connection = connect(immediate)) {
            connection.setAutoCommit(false);
            try {
                T result = operation.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException exception) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    exception.addSuppressed(rollbackFailure);
                }
                throw exception;
            }
        } catch (SQLException exception) {
            throw KernelProblem.unavailable("Could not access kernel storage", exception);
        }
    }

    private Connection connect(boolean immediate) throws SQLException {
        var config = new SQLiteConfig();
        config.setBusyTimeout(10_000);
        config.enforceForeignKeys(true);
        config.setTransactionMode(immediate ? SQLiteConfig.TransactionMode.IMMEDIATE : SQLiteConfig.TransactionMode.DEFERRED);
        return DriverManager.getConnection(url, config.toProperties());
    }

    private static void migrateV1(Connection connection) throws SQLException {
        try (var resource = KernelDatabase.class.getResourceAsStream("/kernel/schema-v1.sql");
             var sql = connection.createStatement()) {
            if (resource == null) {
                throw new SQLException("Kernel schema resource is missing");
            }
            String schema = new String(resource.readAllBytes(), UTF_8);
            for (String statement : schema.split(";")) {
                if (!statement.isBlank()) {
                    sql.execute(statement);
                }
            }
            sql.execute("PRAGMA user_version=1");
        } catch (IOException exception) {
            throw new SQLException("Could not read the kernel schema", exception);
        }
    }

    static void execute(Connection connection, String sql, Object... args) throws SQLException {
        try (var statement = prepare(connection, sql, args)) {
            statement.executeUpdate();
        }
    }

    static <T> T one(Connection connection, String sql, Row<T> row, Object... args) throws SQLException {
        try (var statement = prepare(connection, sql, args); var result = statement.executeQuery()) {
            return result.next() ? row.read(result) : null;
        }
    }

    static <T> List<T> list(Connection connection, String sql, Row<T> row, Object... args) throws SQLException {
        try (var statement = prepare(connection, sql, args); var result = statement.executeQuery()) {
            var values = new ArrayList<T>();
            while (result.next()) {
                values.add(row.read(result));
            }
            return List.copyOf(values);
        }
    }

    private static PreparedStatement prepare(Connection connection, String sql, Object... args) throws SQLException {
        var statement = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement;
        } catch (SQLException exception) {
            statement.close();
            throw exception;
        }
    }

    @FunctionalInterface
    interface Operation<T> {
        T run(Connection connection) throws SQLException;
    }

    @FunctionalInterface
    interface Row<T> {
        T read(ResultSet result) throws SQLException;
    }
}
