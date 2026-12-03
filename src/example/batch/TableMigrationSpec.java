package example.batch;

import java.util.List;

record TableMigrationSpec(String table, String primaryKey, List<ColumnSpec> columns) {
    TableMigrationSpec {
        columns = List.copyOf(columns);
    }

}
