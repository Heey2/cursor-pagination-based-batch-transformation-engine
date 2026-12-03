package example.batch;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import javax.sql.DataSource;

public final class MigrationEngine {
    private final DataSource dataSource;
    private final ForwardProcessor processor;

    public MigrationEngine(DataSource dataSource, int threadCount) {
        this.dataSource = dataSource;
        this.processor = new ForwardProcessor(dataSource, threadCount);
    }

    public void run(int pageSize, Consumer<ForwardProcessor.PageResult> onPage)
            throws SQLException, InterruptedException, ExecutionException {
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageSize must be positive");
        }

        for (TableMigrationSpec spec : MigrationSpecRegistry.getAll()) {
            runTable(spec, pageSize, onPage);
        }
    }

    private void runTable(TableMigrationSpec spec, int pageSize, Consumer<ForwardProcessor.PageResult> onPage)
            throws SQLException, InterruptedException, ExecutionException {
        String sql = buildSelectSql(spec);
        long lastId = 0;
        while (true) {
            List<Row> rows = readPage(spec, sql, lastId, pageSize);
            if (rows.isEmpty()) {
                return;
            }
            var result = processor.process(rows, spec);
            lastId = rows.get(rows.size() - 1).id();
            onPage.accept(result);
        }
    }

    static String buildSelectSql(TableMigrationSpec spec) {
        String columns = spec.columns().stream().map(ColumnSpec::name)
                .collect(Collectors.joining(", "));
        String pending = spec.columns().stream()
                .map(column -> "(" + column.name() + " IS NOT NULL AND LENGTH(" + column.name() + ") <= ?)")
                .collect(Collectors.joining(" OR "));

        // SQL identifiers come from the registered specs.
        return "SELECT " + spec.primaryKey() + ", " + columns + " FROM " + spec.table()
                + " WHERE " + spec.primaryKey() + " > ? AND (" + pending + ")"
                + " ORDER BY " + spec.primaryKey() + " LIMIT ?";
    }

    private List<Row> readPage(TableMigrationSpec spec, String sql, long lastId, int pageSize) throws SQLException {
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(sql)) {
            int parameter = 1;
            statement.setLong(parameter++, lastId);
            for (int column = 0; column < spec.columns().size(); column++) {
                statement.setInt(parameter++, ColumnSpec.LEGACY_MAX_BYTES);
            }
            statement.setInt(parameter, pageSize);

            List<Row> rows = new ArrayList<>();
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    Map<String, String> values = new LinkedHashMap<>();
                    for (ColumnSpec column : spec.columns()) {
                        values.put(column.name(), result.getString(column.name()));
                    }
                    rows.add(new Row(result.getLong(spec.primaryKey()), values));
                }
            }
            return rows;
        }
    }

    record Row(long id, Map<String, String> values) {}
}
