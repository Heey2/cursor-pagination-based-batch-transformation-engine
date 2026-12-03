package example.batch;

import static java.nio.charset.StandardCharsets.UTF_8;

record ColumnSpec(String name, Profile profile) {
    static final int LEGACY_MAX_BYTES = 60;

    static ColumnSpec contact(String name) {
        return new ColumnSpec(name, Profile.CONTACT);
    }

    static ColumnSpec address(String name) {
        return new ColumnSpec(name, Profile.ADDRESS);
    }

    String convert(String value) {
        if (value.isBlank() || value.getBytes(UTF_8).length > LEGACY_MAX_BYTES) {
            throw new IllegalArgumentException("Expected a legacy value");
        }
        // The mock envelope keeps the result outside the legacy length range.
        return value + profile.mockEnvelope;
    }

    enum Profile {
        CONTACT("C"),
        ADDRESS("A");

        private final String mockEnvelope;

        Profile(String padding) {
            this.mockEnvelope = padding.repeat(LEGACY_MAX_BYTES);
        }
    }
}
