package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Wall;
import com.sh3d.mcp.bridge.HomeAccessor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.sh3d.mcp.command.handler.InputContractTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Дуга ограничивается в градусах до изменения стены, включая вызовы в пакете. */
class WallArcExtentLimitTest {
    static Stream<Arguments> unsafeArcs() {
        return Stream.of(270.001, 360.0, 359.99998, 1e6, -270.001, -360.0, -359.99998, -1e6)
                .flatMap(degrees -> Stream.of(false, true).map(batch -> Arguments.of(degrees, batch)));
    }

    static Stream<Arguments> acceptedArcs() {
        return Stream.of(270.0, -270.0, 45.0, -45.0, 0.0, (Double) null)
                .flatMap(degrees -> Stream.of(false, true).map(batch -> Arguments.of(degrees, batch)));
    }

    @ParameterizedTest(name = "arcExtent={0}, batch={1}")
    @MethodSource("unsafeArcs")
    void oversizedArcIsRejectedBeforeAnyWallPropertyChanges(double degrees, boolean inBatch) {
        Home home = new Home();
        GuardedWall wall = new GuardedWall();
        wall.setArcExtent((float) Math.toRadians(30));
        home.addWall(wall);
        McpClient client = new McpClient(new HomeAccessor(home, null));
        String before = ModelDump.of(home);
        List<String> changes = recordChanges(home);

        Map<String, Object> result = call(client, map("id", wall.getId(), "xStart", 25, "height", 300,
                "arcExtent", degrees, "color", "#FF0000"), inBatch);

        boolean error;
        String message;
        if (inBatch) {
            assertEquals(Boolean.FALSE, result.get("isError"), text(result));
            List<Map<String, Object>> entries = batchResults(result);
            assertEquals(1, entries.size());
            error = "error".equals(entries.get(0).get("status"));
            message = String.valueOf(entries.get(0).get("message"));
        } else {
            error = Boolean.TRUE.equals(result.get("isError"));
            message = text(result);
        }

        assertAll(
                () -> assertTrue(error, "Ожидался отказ для arcExtent=" + degrees + ": " + text(result)),
                () -> assertTrue(message.contains("arcExtent")
                                && Pattern.compile("(?<![\\d.])270(?:\\.0+)?(?![\\d.Ee])").matcher(message).find(),
                        "Ошибка должна называть arcExtent и предел 270: " + message),
                () -> assertFalse(message.startsWith("Internal error"), message),
                () -> assertTrue(wall.blockedWrites.isEmpty(),
                        "Проверка должна сработать до setArcExtent: " + wall.blockedWrites),
                () -> assertEquals(Collections.emptyList(), changes, "До отказа не должно быть изменений стены"),
                () -> assertEquals("", ModelDump.diff(before, ModelDump.of(home)),
                        "Не должны примениться ни дуга, ни другие свойства стены"));
    }

    @ParameterizedTest(name = "Допустимая дуга: {0}, batch={1}")
    @MethodSource("acceptedArcs")
    void boundaryArcsAndStraightWallsKeepTheirMeaning(Double degrees, boolean inBatch) {
        Home home = new Home();
        Wall wall = new Wall(0, 0, 500, 0, 10, 250);
        wall.setArcExtent((float) Math.toRadians(30));
        home.addWall(wall);
        McpClient client = new McpClient(new HomeAccessor(home, null));

        Map<String, Object> result = call(client, map("id", wall.getId(), "arcExtent", degrees), inBatch);

        assertEquals(Boolean.FALSE, result.get("isError"), text(result));
        Map<String, Object> wallData;
        if (inBatch) {
            List<Map<String, Object>> entries = batchResults(result);
            assertEquals(1, entries.size());
            assertEquals("ok", entries.get(0).get("status"), entries.get(0).toString());
            wallData = object(entries.get(0).get("data"));
        } else {
            wallData = data(result);
        }
        if (degrees == null) {
            assertNull(wall.getArcExtent(), "null выпрямляет уже изогнутую стену");
            assertNull(wallData.get("arcExtent"));
        } else {
            assertNotNull(wall.getArcExtent());
            assertEquals(Math.toRadians(degrees), wall.getArcExtent(), 1e-6);
            assertEquals(degrees, ((Number) wallData.get("arcExtent")).doubleValue(), 0.01);
        }
        assertEquals(0f, wall.getXStart());
        assertEquals(250f, wall.getHeight());
        assertEquals(1, home.getWalls().size());
    }

    private static Map<String, Object> call(McpClient client, Map<String, Object> arguments, boolean batch) {
        return batch ? client.call("batch_commands", map("commands", list(
                map("action", "modify_wall", "params", arguments)))) : client.call("modify_wall", arguments);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value) {
        assertTrue(value instanceof Map, String.valueOf(value));
        return (Map<String, Object>) value;
    }

    /** Опасное значение только записывается в журнал попыток и никогда не попадает в геометрию SH3D. */
    private static final class GuardedWall extends Wall {
        final List<Float> blockedWrites = new ArrayList<>();

        GuardedWall() {
            super(0, 0, 500, 0, 10, 250);
        }

        @Override
        public void setArcExtent(Float radians) {
            if (radians != null && Math.abs(radians) > (float) Math.toRadians(270)) {
                blockedWrites.add(radians);
                return;
            }
            super.setArcExtent(radians);
        }
    }
}
