package example.batch;

import com.mysql.cj.jdbc.MysqlDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Run against an empty MySQL test database. Supply BATCH_TEST_MYSQL_URL,
 * BATCH_TEST_MYSQL_USER and, if needed, BATCH_TEST_MYSQL_PASSWORD.
 *
 * PowerShell from the repository root, with a Connector/J jar path in $driver:
 * $out = Join-Path ([IO.Path]::GetTempPath()) ("batch-engine-" + [guid]::NewGuid())
 * javac -cp $driver -d $out (Get-ChildItem src,test -Recurse -Filter *.java).FullName
 * java -cp "$out;$driver" example.batch.MigrationEngineMySqlTest
 */
public final class MigrationEngineMySqlTest {
    private final MysqlDataSource dataSource;

    private MigrationEngineMySqlTest(MysqlDataSource dataSource) {
        this.dataSource = dataSource;
    }

    public static void main(String[] args) throws Exception {
        var dataSource = new MysqlDataSource();
        dataSource.setURL(requiredEnvironment("BATCH_TEST_MYSQL_URL"));
        dataSource.setUser(requiredEnvironment("BATCH_TEST_MYSQL_USER"));
        dataSource.setPassword(System.getenv().getOrDefault("BATCH_TEST_MYSQL_PASSWORD", ""));
        new MigrationEngineMySqlTest(dataSource).run();
    }

    private void run() throws Exception {
        try (var connection = dataSource.getConnection();
             var statement = connection.createStatement()) {
            try (var tables = statement.executeQuery("SHOW TABLES")) {
                require(!tables.next(), "Use an empty MySQL test database");
            }

            var createdTables = new ArrayList<String>();
            try {
                for (var spec : MigrationSpecRegistry.getAll()) {
                    statement.executeUpdate(createTableSql(spec));
                    createdTables.add(spec.table());
                }
                System.out.println("MySQL " + connection.getMetaData().getDatabaseProductVersion());
                convertsByPolicyAcrossPagesAndSkipsOnRerun();
                System.out.println("PASS column policies, cursor paging, and completed-row rerun");
                isolatesAnInvalidRow();
                System.out.println("PASS row failure isolation");
                rollsBackOnlyTheFailedPage();
                System.out.println("PASS page rollback and previous commit");
            } finally {
                for (String table : createdTables) {
                    statement.executeUpdate("DROP TABLE " + table);
                }
            }
        }
    }

    private void convertsByPolicyAcrossPagesAndSkipsOnRerun() throws Exception {
        var fixtures = List.of(
                new Destination(3, "same", "same"),
                new Destination(10, "phone-10", null),
                new Destination(15, "phone-15", "address-15"),
                new Destination(25, "phone-25", null),
                new Destination(50, "phone-50", "address-50"));
        seed(fixtures);

        var pages = runBatch(2);
        require(pages.size() == 3 && pages.stream().map(ForwardProcessor.PageResult::submittedRows)
                .toList().equals(List.of(2, 2, 1)), "Expected all three pages to be submitted");
        require(pages.stream().allMatch(page -> page.failedIds().isEmpty()), "Unexpected conversion failure");

        var converted = readDestinations();
        require(converted.equals(fixtures.stream().map(MigrationEngineMySqlTest::expectedConversion).toList()),
                "Every target should use its declared policy, with sparse keys preserved");
        require(runBatch(2).isEmpty(), "Completed rows should not appear in a rerun");
        require(readDestinations().equals(converted), "Rerun should leave completed values unchanged");
    }

    private void isolatesAnInvalidRow() throws Exception {
        var first = new Destination(1, "phone-1", "address-1");
        var invalid = new Destination(2, " ", "address-2");
        var last = new Destination(3, "phone-3", null);
        seed(List.of(first, invalid, last));

        var pages = runBatch(3);
        require(pages.size() == 1 && pages.get(0).submittedRows() == 2
                        && pages.get(0).failedIds().equals(List.of(invalid.id())),
                "Expected the invalid row alone to fail");
        require(readDestinations().equals(List.of(expectedConversion(first), invalid, expectedConversion(last))),
                "Valid rows should commit while the invalid row stays unchanged");
    }

    private void rollsBackOnlyTheFailedPage() throws Exception {
        var first = new Destination(1, "phone-1", "address-1");
        var second = new Destination(2, "phone-2", "address-2");
        var validOnFailedPage = new Destination(3, "phone-3", null);
        var blockedOnFailedPage = new Destination(4, "phone-4", "blocked-address");
        seed(List.of(first, second, validOnFailedPage, blockedOnFailedPage));

        var pages = new ArrayList<ForwardProcessor.PageResult>();
        try {
            new MigrationEngine(dataSource, 2).run(2, pages::add);
            throw new AssertionError("Expected MySQL to reject the second page");
        } catch (SQLException expected) {
            require(expected.getErrorCode() == 3819, "Expected a MySQL CHECK violation: " + expected);
        }

        // Row 3 updates only its phone, so its JDBC group runs before row 4's phone-and-address group.
        require(pages.size() == 1 && pages.get(0).submittedRows() == 2,
                "Only the first page should report a commit");
        require(readDestinations().equals(List.of(
                        expectedConversion(first), expectedConversion(second), validOnFailedPage, blockedOnFailedPage)),
                "The previous commit should survive and both rows on the failed page should stay unchanged");
    }

    private List<ForwardProcessor.PageResult> runBatch(int pageSize) throws Exception {
        var pages = new ArrayList<ForwardProcessor.PageResult>();
        new MigrationEngine(dataSource, 2).run(pageSize, pages::add);
        return pages;
    }

    private void seed(List<Destination> rows) throws SQLException {
        try (var connection = dataSource.getConnection();
             var clear = connection.createStatement();
             var insert = connection.prepareStatement("""
                     INSERT INTO shipping_destination (destination_id, recipient_phone, address_line1)
                     VALUES (?, ?, ?)
                     """)) {
            clear.executeUpdate("DELETE FROM shipping_destination");
            for (var row : rows) {
                insert.setLong(1, row.id());
                insert.setString(2, row.phone());
                insert.setString(3, row.address());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private List<Destination> readDestinations() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             var statement = connection.createStatement();
             var rows = statement.executeQuery("""
                     SELECT destination_id, recipient_phone, address_line1
                     FROM shipping_destination ORDER BY destination_id
                     """)) {
            var result = new ArrayList<Destination>();
            while (rows.next()) {
                result.add(new Destination(rows.getLong(1), rows.getString(2), rows.getString(3)));
            }
            return result;
        }
    }

    private static String createTableSql(TableMigrationSpec spec) {
        String columns = spec.columns().stream()
                .map(column -> column.name() + " VARCHAR(255)")
                .collect(Collectors.joining(", "));
        String check = spec.table().equals("shipping_destination")
                ? ", CHECK (address_line1 NOT LIKE 'blocked-%' OR LENGTH(address_line1) <= "
                        + ColumnSpec.LEGACY_MAX_BYTES + ")"
                : "";
        return "CREATE TABLE " + spec.table() + " (" + spec.primaryKey() + " BIGINT PRIMARY KEY, "
                + columns + check + ") ENGINE=InnoDB";
    }

    private static Destination expectedConversion(Destination row) {
        var phone = row.phone() + "C".repeat(ColumnSpec.LEGACY_MAX_BYTES);
        var address = row.address() == null ? null : row.address() + "A".repeat(ColumnSpec.LEGACY_MAX_BYTES);
        return new Destination(row.id(), phone, address);
    }

    private static String requiredEnvironment(String name) {
        var value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Set " + name + " for an empty test database");
        }
        return value;
    }

    private static void require(boolean result, String message) {
        if (!result) {
            throw new AssertionError(message);
        }
    }

    private record Destination(long id, String phone, String address) {}
}
