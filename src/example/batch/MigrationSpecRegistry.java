package example.batch;

import java.util.List;

import static example.batch.ColumnSpec.address;
import static example.batch.ColumnSpec.contact;

final class MigrationSpecRegistry {
    private static final List<TableMigrationSpec> SPECS = List.of(
            new TableMigrationSpec("customer_contact", "customer_id", List.of(
                    contact("phone_number"), contact("email"))),
            new TableMigrationSpec("shipping_destination", "destination_id", List.of(
                    contact("recipient_phone"), address("address_line1"), address("address_line2"))),
            new TableMigrationSpec("order_recipient", "order_id", List.of(
                    contact("recipient_phone"))),
            new TableMigrationSpec("return_pickup", "pickup_id", List.of(
                    contact("pickup_phone"), address("pickup_address"))),
            new TableMigrationSpec("billing_contact", "billing_id", List.of(
                    contact("billing_email"), address("billing_address")))
    );

    private MigrationSpecRegistry() {}

    static List<TableMigrationSpec> getAll() {
        return SPECS;
    }
}
