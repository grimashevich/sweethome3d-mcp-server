package com.sh3d.mcp.command;

import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.util.SchemaBuilder;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Новая команда подпадает под правило только благодаря объявленным в схеме единицам. */
class CommandRegistryInputLimitsTest {
    @Test
    void newCommandsAreCheckedBeforeTheirHandlerRuns() {
        FutureCommand handler = new FutureCommand(SchemaBuilder.create()
                .raw("geometry", SchemaBuilder.create().array("positions",
                        SchemaBuilder.arrayDef("Positions in centimeters")
                                .itemsOfType("integer").build()).build())
                .build());
        Response response = dispatch(handler, Collections.singletonMap("geometry",
                Collections.singletonMap("positions", List.of(0, -100001))));

        assertTrue(response.isError());
        assertTrue(response.getMessage().contains("geometry.positions[1]"), response.getMessage());
        assertTrue(response.getMessage().contains("100000"), response.getMessage());
        assertFalse(handler.executed);
    }

    @ParameterizedTest
    @ValueSource(doubles = {-100000, 100000})
    void exactBoundariesReachTheHandler(double value) {
        FutureCommand handler = new FutureCommand(SchemaBuilder.create()
                .nullableNumber("coordinate", "Position in cm").build());

        assertTrue(dispatch(handler, Collections.singletonMap("coordinate", value)).isOk());
        assertTrue(handler.executed);
    }

    @Test
    void numericStringsCannotBypassTheLimit() {
        FutureCommand handler = new FutureCommand(SchemaBuilder.create()
                .number("coordinate", "Position in cm").build());
        Response response = dispatch(handler, Collections.singletonMap("coordinate", "100000.0001"));

        assertTrue(response.isError());
        assertTrue(response.getMessage().contains("coordinate"), response.getMessage());
        assertTrue(response.getMessage().contains("100000"), response.getMessage());
        assertFalse(handler.executed);
    }

    @Test
    void parametersWithOtherUnitsKeepTheirPreviousMeaning() {
        FutureCommand handler = new FutureCommand(SchemaBuilder.create()
                .number("angle", "Angle in degrees").integer("color", "RGB color").build());

        assertTrue(dispatch(handler, Map.of("angle", 1e18, "color", 0xFFFFFF)).isOk());
        assertTrue(handler.executed);
    }

    @Test
    void checkingTheSchemaDoesNotCountAsReadingAParameter() {
        FutureCommand handler = new FutureCommand(SchemaBuilder.create()
                .number("coordinate", "Position in cm").build());
        Response response = dispatch(handler, Collections.singletonMap("coordinate", 10));

        assertTrue(response.isOk());
        assertEquals(List.of("Unknown parameters ignored: [coordinate]"), response.getData().get("_warnings"));
    }

    private static Response dispatch(FutureCommand handler, Map<String, Object> params) {
        CommandRegistry registry = new CommandRegistry();
        registry.register("future_command", handler);
        return registry.dispatch(new Request("future_command", params), null);
    }

    private static final class FutureCommand implements CommandHandler, CommandDescriptor {
        private final Map<String, Object> schema;
        private boolean executed;

        FutureCommand(Map<String, Object> schema) {
            this.schema = schema;
        }

        @Override
        public Response execute(Request request, HomeAccessor accessor) {
            executed = true;
            return Response.ok(Collections.emptyMap());
        }

        @Override
        public String getDescription() {
            return "A command registered after the input limit was introduced.";
        }

        @Override
        public Map<String, Object> getSchema() {
            return schema;
        }
    }
}
