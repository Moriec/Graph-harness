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
                int current = one(connection, "PRAGMA user_version", row -> row.getInt(1));
                if (current < 0 || current > 10) {
                    throw new SQLException("Unsupported kernel schema version: " + current);
                }
                if (current < 1) {
                    migrate(connection, 1);
                }
                if (current < 2) {
                    migrate(connection, 2);
                    PresetLibrary.seed(connection);
                }
                if (current < 3) {
                    migrate(connection, 3);
                }
                if (current < 4) {
                    migrate(connection, 4);
                }
                if (current < 5) {
                    migrate(connection, 5);
                }
                PresetLibrary.installPracticalTeams(connection);
                if (current < 6) {
                    migrate(connection, 6);
                    BuiltinAgentTemplates.install(connection);
                }
                if (current < 7) migrate(connection, 7);
                if (current < 8) migrate(connection, 8);
                if (current < 9) {
                    migrate(connection, 9);
                    BuiltinAgentTemplates.upgradeRolePermissions(connection);
                }
                if (current < 10) migrate(connection, 10);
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
            try (var sql = connection.createStatement()) {
                T result = operation.run(connection);
                // SQLite JDBC commit() immediately begins another transaction, which could fail after committing.
                sql.execute("COMMIT");
                return result;
            } catch (SQLException | RuntimeException exception) {
                try (var sql = connection.createStatement()) {
                    sql.execute("ROLLBACK");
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

    private static void migrate(Connection connection, int version) throws SQLException {
        try (var resource = KernelDatabase.class.getResourceAsStream("/kernel/schema-v" + version + ".sql");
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
            sql.execute("PRAGMA user_version=" + version);
        } catch (IOException exception) {
            throw new SQLException("Could not read the kernel schema", exception);
        }
    }

    static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
        return one(connection, "SELECT 1 FROM pragma_table_info(?) WHERE name = ?",
            row -> row.getInt(1), table, column) != null;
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
