package com.flashsale.test;

import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Checks events against the schemas in contracts/events. */
public final class Contracts {

    private static final SchemaRegistry SCHEMAS =
            SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);

    private Contracts() {
    }

    /** @return the problems found, empty when the event is valid */
    public static List<String> problems(String schema, String event) {
        // Maven runs each module's tests in that module's directory.
        var file = Path.of("..", "contracts", "events", schema + ".schema.json");
        try {
            return SCHEMAS.getSchema(Files.readString(file), InputFormat.JSON)
                    .validate(event, InputFormat.JSON, context ->
                            context.executionConfig(config -> config.formatAssertionsEnabled(true)))
                    .stream().map(Object::toString).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
