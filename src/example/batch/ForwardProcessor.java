package example.batch;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import javax.sql.DataSource;

public final class ForwardProcessor {
    private final DataSource dataSource;
    private final int threadCount;

    ForwardProcessor(DataSource dataSource, int threadCount) {
        if (threadCount <= 0) {
            throw new IllegalArgumentException("threadCount must be positive");
        }
        this.dataSource = dataSource;
        this.threadCount = threadCount;
    }

    PageResult process(List<MigrationEngine.Row> rows, TableMigrationSpec spec)
            throws SQLException, InterruptedException, ExecutionException {
        Map<String, List<RowUpdate>> groups = new LinkedHashMap<>();
        List<Long> failures = new ArrayList<>();
        var executor = Executors.newFixedThreadPool(threadCount);
        try {
            int chunkSize = Math.max(1, (int) Math.ceil((double) rows.size() / threadCount));
            List<Callable<List<RowUpdate>>> tasks = new ArrayList<>();
            for (int start = 0; start < rows.size(); start += chunkSize) {
                var chunk = rows.subList(start, Math.min(start + chunkSize, rows.size()));
                tasks.add(() -> chunk.stream().map(row -> convertRow(row, spec)).toList());
            }
            for (var future : executor.invokeAll(tasks)) {
                for (RowUpdate update : future.get()) {
                    if (update.failed()) {
                        failures.add(update.id());
                    } else if (update.sql() != null) {
                        groups.computeIfAbsent(update.sql(), ignored -> new ArrayList<>()).add(update);
                    }
                }
            }
        } finally {
            executor.shutdownNow();
        }
        return new PageResult(spec.table(), writePage(groups), failures);
    }

    private RowUpdate convertRow(MigrationEngine.Row row, TableMigrationSpec spec) {
        Map<String, String> updates = new LinkedHashMap<>();
        try {
            for (ColumnSpec column : spec.columns()) {
                String value = row.values().get(column.name());
                if (value != null && !value.isEmpty()) {
                    updates.put(column.name(), column.convert(value));
                }
            }
        } catch (IllegalArgumentException invalidInput) {
            return new RowUpdate(row.id(), null, List.of(), true);
        }

        if (updates.isEmpty()) {
            return new RowUpdate(row.id(), null, List.of(), false);
        }

        String assignments = updates.keySet().stream().map(column -> column + " = ?")
                .collect(Collectors.joining(", "));
        String sql = "UPDATE " + spec.table() + " SET " + assignments
                + " WHERE " + spec.primaryKey() + " = ?";
        return new RowUpdate(row.id(), sql, List.copyOf(updates.values()), false);
    }

    private int writePage(Map<String, List<RowUpdate>> groups) throws SQLException {
        if (groups.isEmpty()) {
            return 0;
        }
        int submittedRows = 0;
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                for (var group : groups.entrySet()) {
                    try (var statement = connection.prepareStatement(group.getKey())) {
                        for (RowUpdate update : group.getValue()) {
                            int parameter = 1;
                            for (String value : update.values()) {
                                statement.setString(parameter++, value);
                            }
                            statement.setLong(parameter, update.id());
                            statement.addBatch();
                        }
                        for (int count : statement.executeBatch()) {
                            if (count == Statement.EXECUTE_FAILED) {
                                throw new SQLException("Batch entry failed");
                            }
                        }
                        submittedRows += group.getValue().size();
                    }
                }
                connection.commit();
            } catch (SQLException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        }
        return submittedRows;
    }

    public record PageResult(String table, int submittedRows, List<Long> failedIds) {
        public PageResult {
            failedIds = List.copyOf(failedIds);
        }
    }

    private record RowUpdate(long id, String sql, List<String> values, boolean failed) {}
}
