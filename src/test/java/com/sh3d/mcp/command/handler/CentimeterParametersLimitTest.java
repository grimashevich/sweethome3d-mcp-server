package com.sh3d.mcp.command.handler;

import com.sh3d.mcp.bridge.CommandException;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandDescriptor;
import com.sh3d.mcp.command.CommandHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.sh3d.mcp.command.handler.InputContractTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Сантиметровые входы из схем всех команд ограничены по модулю до изменения сцены. */
class CentimeterParametersLimitTest {
    private static final double LIMIT = 100000;
    private static final String RENDER_BLOCKED = "test: rendering was blocked before it started";
    private static final Pattern CENTIMETERS = Pattern.compile("(?i)(?<![a-z])(?:cm|centimeters)(?![a-z])");
    private static final Pattern LIMIT_TOKEN = Pattern.compile("(?<![\\d.])100000(?:\\.0+)?(?![\\d.Ee])");
    private static final Pattern PATH_PART = Pattern.compile("([^.\\[\\]]+)|\\[(\\d*)]");

    @TempDir
    private static Path tempDir;

    @BeforeAll
    static void createTexture() throws IOException {
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        assertTrue(ImageIO.write(image, "png", tempDir.resolve("texture.png").toFile()));
    }

    static Stream<Arguments> outsideLimit() {
        return centimeterParameters().stream().flatMap(parameter -> Stream.of(100000.5, -100001.0, 1e18)
                .flatMap(value -> Stream.of(false, true).map(batch -> Arguments.of(parameter, value, batch))));
    }

    static Stream<Arguments> boundaries() {
        return centimeterParameters().stream().flatMap(parameter -> Stream.of(LIMIT, -LIMIT)
                .flatMap(value -> Stream.of(false, true).map(batch -> Arguments.of(parameter, value, batch))));
    }

    static Stream<Parameter> parameters() {
        return centimeterParameters().stream();
    }

    @ParameterizedTest(name = "{0}={1}, batch={2}")
    @MethodSource("outsideLimit")
    void oversizedInputIsRejectedBeforeAnySceneChange(Parameter parameter, double value, boolean inBatch) {
        Outcome outcome = run(parameter, value, inBatch);

        assertAll(
                () -> assertTrue(outcome.error, "Ожидался отказ по пределу: " + outcome.message),
                () -> assertLimitMessage(outcome.message, parameter.name()),
                () -> assertEquals(Collections.emptyList(), outcome.changes,
                        "До отказа не должно быть даже временных изменений сцены"),
                () -> assertEquals("", ModelDump.diff(outcome.before, outcome.after),
                        "Отклонённая команда не должна создавать или изменять объекты"));
    }

    @ParameterizedTest(name = "{0}={1}, batch={2}")
    @MethodSource("boundaries")
    void exactBoundaryIsNotRejectedAsOversized(Parameter parameter, double value, boolean inBatch) {
        Outcome outcome = run(parameter, value, inBatch);

        if ("export_video".equals(parameter.command)) {
            assertTrue(outcome.error);
            assertTrue(outcome.message.contains(RENDER_BLOCKED), outcome.message);
        } else if (outcome.error) {
            // Значение после «got» может совпадать с пределом в ошибке о знаке длины.
            String reason = outcome.message.replaceAll("(?i)got\\s*:?\\s*[-+]?100000(?:\\.0)?(?:[Ee][+-]?0)?", "got VALUE");
            assertFalse(LIMIT_TOKEN.matcher(reason).find(), "Ровно на границе допустима другая ошибка, "
                    + "но не отказ по пределу: " + outcome.message);
        }
    }

    /** Малое значение доказывает, что у каждого случая задан рабочий запрос и существующий объект. */
    @ParameterizedTest(name = "Рабочий запрос: {0}")
    @MethodSource("parameters")
    void ordinaryInputReachesTheCommand(Parameter parameter) {
        Outcome outcome = run(parameter, null, false);
        if ("render_photo".equals(parameter.command) || "export_video".equals(parameter.command)) {
            assertTrue(outcome.error);
            assertTrue(outcome.message.contains(RENDER_BLOCKED), outcome.message);
        } else {
            assertFalse(outcome.error, "Неверная заготовка запроса " + parameter + ": " + outcome.message);
        }
    }

    @Test
    void schemaWalkKeepsAllKnownCentimeterParameters() {
        Set<String> found = centimeterParameters().stream().map(Parameter::toString)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> expected = new TreeSet<>();
        add(expected, "add_dimension_line", "xStart", "yStart", "xEnd", "yEnd", "offset");
        add(expected, "add_label", "x", "y", "elevation");
        add(expected, "add_level", "elevation", "height", "floorThickness");
        add(expected, "create_room_polygon", "points[].x", "points[].y");
        add(expected, "create_wall", "xStart", "yStart", "xEnd", "yEnd", "thickness", "height");
        add(expected, "create_walls", "x", "y", "width", "height", "thickness", "wallHeight");
        add(expected, "duplicate_objects", "offsetX", "offsetY");
        add(expected, "generate_shape", "width", "depth", "height", "elevation", "x", "y", "radius",
                "radiusBottom", "radiusTop", "outerRadius", "innerRadius", "majorRadius", "minorRadius",
                "wallThickness", "polygon[][0]", "polygon[][1]", "vertices[][0]", "vertices[][1]", "vertices[][2]",
                "operandA.width", "operandA.depth", "operandA.height", "operandA.radius",
                "operandA.offsetX", "operandA.offsetY", "operandA.offsetZ",
                "operandB.width", "operandB.depth", "operandB.height", "operandB.radius",
                "operandB.offsetX", "operandB.offsetY", "operandB.offsetZ",
                "uvs[][0]", "uvs[][1]", "textureWidth", "textureHeight");
        add(expected, "export_video", "keyframes[].x", "keyframes[].y", "keyframes[].z",
                "keyframes[].lookAt.x", "keyframes[].lookAt.y", "keyframes[].lookAt.z");
        add(expected, "modify_dimension_line", "xStart", "yStart", "xEnd", "yEnd", "offset");
        add(expected, "modify_furniture", "x", "y", "width", "depth", "height", "elevation");
        add(expected, "modify_label", "x", "y", "elevation");
        add(expected, "modify_wall", "xStart", "yStart", "xEnd", "yEnd", "height", "heightAtEnd", "thickness");
        add(expected, "place_door_or_window", "elevation");
        add(expected, "place_furniture", "x", "y", "elevation");
        add(expected, "render_photo", "x", "y", "z");
        add(expected, "set_camera", "x", "y", "z", "lookAt.x", "lookAt.y", "lookAt.z");
        assertFalse(found.contains("generate_shape.operandA.divisions"), "divisions не измеряется в сантиметрах");
        assertFalse(found.contains("generate_shape.operandB.divisions"), "divisions не измеряется в сантиметрах");
        expected.removeAll(found);
        assertEquals(Collections.emptySet(), expected, "Из обхода исчезли сантиметровые параметры");
        System.out.println("Сантиметровые параметры схем (" + found.size() + "): " + found);
    }

    /** Ни один объект команды создания не должен успеть попасть в пустую сцену. */
    @ParameterizedTest
    @ValueSource(strings = {"create_wall", "create_walls", "create_room_polygon"})
    void invalidCreationAddsNothingToAnEmptyHome(String command) {
        com.eteks.sweethome3d.model.Home home = new com.eteks.sweethome3d.model.Home();
        McpClient client = new McpClient(new HomeAccessor(home, null));
        String before = ModelDump.of(home);
        List<String> changes = recordChanges(home);
        String parameter;
        Map<String, Object> arguments;
        if ("create_room_polygon".equals(command)) {
            parameter = "y";
            arguments = map("points", list(map("x", 0, "y", 0), map("x", 100, "y", 0),
                    map("x", 100, "y", 100), map("x", 0, "y", 1e18)));
        } else if ("create_walls".equals(command)) {
            parameter = "wallHeight";
            arguments = map("x", 0, "y", 0, "width", 100, "height", 100, "wallHeight", 1e18);
        } else {
            parameter = "xEnd";
            arguments = map("xStart", 0, "yStart", 0, "xEnd", 1e18, "yEnd", 100);
        }

        Map<String, Object> result = client.call(command, arguments);

        assertAll(
                () -> assertEquals(Boolean.TRUE, result.get("isError"), text(result)),
                () -> assertLimitMessage(text(result), parameter),
                () -> assertTrue(home.getWalls().isEmpty(), "Не должно появиться ни одной стены"),
                () -> assertTrue(home.getRooms().isEmpty(), "Не должно появиться ни одной комнаты"),
                () -> assertEquals(Collections.emptyList(), changes, "Не должно быть попыток изменения сцены"),
                () -> assertEquals("", ModelDump.diff(before, ModelDump.of(home))));
    }

    @Test
    void badNestedPointInBatchDoesNotCreateARoomAndNextCommandStillRuns() {
        EverythingScene scene = new EverythingScene();
        String before = ModelDump.of(scene.home);
        McpClient client = new McpClient(scene.accessor);
        List<String> changes = recordChanges(scene.home);

        Map<String, Object> result = client.call("batch_commands", map("commands", list(
                map("action", "create_room_polygon", "params", map("points", list(
                        map("x", 0, "y", 0), map("x", 100, "y", 0), map("x", -100001, "y", 100)))),
                map("action", "list_categories", "params", map()))));

        assertEquals(Boolean.FALSE, result.get("isError"), text(result));
        List<Map<String, Object>> entries = batchResults(result);
        assertEquals(2, entries.size());
        assertAll(
                () -> assertEquals("error", entries.get(0).get("status"), entries.get(0).toString()),
                () -> assertLimitMessage(String.valueOf(entries.get(0).get("message")), "x"),
                () -> assertEquals("ok", entries.get(1).get("status"), entries.get(1).toString()),
                () -> assertEquals(1, ((Number) data(result).get("failed")).intValue()),
                () -> assertEquals(1, ((Number) data(result).get("succeeded")).intValue()),
                () -> assertEquals(Collections.emptyList(), changes),
                () -> assertEquals("", ModelDump.diff(before, ModelDump.of(scene.home))));
    }

    private static void assertLimitMessage(String message, String parameter) {
        assertTrue(message != null && Pattern.compile("\\b" + Pattern.quote(parameter) + "\\b").matcher(message).find(),
                "Ошибка должна называть параметр '" + parameter + "': " + message);
        assertTrue(LIMIT_TOKEN.matcher(message).find(), "Ошибка должна называть предел 100000: " + message);
        assertFalse(message.startsWith("Internal error"), "Нужна ошибка входного параметра: " + message);
    }

    @SuppressWarnings("unchecked")
    private Outcome run(Parameter parameter, Double value, boolean inBatch) {
        EverythingScene scene = new EverythingScene();
        Map<String, Object> arguments = request(parameter, scene);
        if (value != null) {
            parameter.set(arguments, value);
        }
        if ("generate_shape".equals(parameter.command)) {
            Map<String, Object> run = (Map<String, Object>) FullSh3dRuntime.call(
                    CentimeterShapeScenario.class.getName(), "run", arguments, inBatch);
            return new Outcome((Map<String, Object>) run.get("result"), inBatch,
                    (String) run.get("before"), (String) run.get("after"), (List<String>) run.get("changes"));
        }
        HomeAccessor accessor = scene.accessor;
        if ("render_photo".equals(parameter.command) || "export_video".equals(parameter.command)) {
            // Подмена останавливает только выполнение рендера; проверка входа остаётся настоящей.
            accessor = new HomeAccessor(scene.home, null) {
                @Override public <T> T runOnEDT(Callable<T> task) {
                    throw new CommandException(RENDER_BLOCKED);
                }
            };
        }
        McpClient client = new McpClient(accessor);
        String before = ModelDump.of(scene.home);
        List<String> changes = recordChanges(scene.home);
        Map<String, Object> result = inBatch
                ? client.call("batch_commands", map("commands", list(
                        map("action", parameter.command, "params", arguments))))
                : client.call(parameter.command, arguments);
        return new Outcome(result, inBatch, before, ModelDump.of(scene.home), changes);
    }

    private static Map<String, Object> request(Parameter parameter, EverythingScene scene) {
        switch (parameter.command) {
            case "add_dimension_line":
                return map("xStart", 0, "yStart", 100, "xEnd", 200, "yEnd", 100, "offset", 20);
            case "add_label": return map("text", "Надпись", "x", 10, "y", 20, "elevation", 5);
            case "add_level": return map("name", "Этаж", "elevation", 300, "height", 250, "floorThickness", 12);
            case "create_room_polygon":
                return map("points", list(map("x", 0, "y", 0), map("x", 100, "y", 0), map("x", 100, "y", 100)));
            case "create_wall":
                return map("xStart", 0, "yStart", 100, "xEnd", 200, "yEnd", 100, "height", 250, "thickness", 10);
            case "create_walls":
                return map("x", 600, "y", 0, "width", 300, "height", 200, "thickness", 10, "wallHeight", 250);
            case "duplicate_objects": return map("ids", list(scene.table.getId()), "offsetX", 20, "offsetY", 30);
            case "generate_shape": return shapeRequest(parameter.path);
            case "modify_dimension_line":
                return map("id", scene.dimensionLine.getId(), "xStart", 10, "yStart", -60, "xEnd", 490,
                        "yEnd", -60, "offset", 30);
            case "modify_furniture":
                return map("id", scene.table.getId(), "x", 210, "y", 220, "elevation", 5,
                        "width", 100, "depth", 70, "height", 70, "name", "Другой стол");
            case "modify_label":
                return map("id", scene.label.getId(), "text", "Другая надпись", "x", 110, "y", 310, "elevation", 10);
            case "modify_wall":
                return map("id", scene.wall.getId(), "xStart", 10, "yStart", 20, "xEnd", 480, "yEnd", 20,
                        "height", 260, "heightAtEnd", 270, "thickness", 12);
            case "place_door_or_window":
                return map("wallId", scene.wall.getId(), "catalogId", "test#door", "elevation", 10);
            case "place_furniture": return map("catalogId", "test#chair", "x", 100, "y", 120, "elevation", 10);
            case "export_video":
                List<Object> keyframes;
                if (parameter.path.startsWith("keyframes[].lookAt.")) {
                    keyframes = list(
                            map("x", 0, "y", 0, "z", 170, "lookAt", map("x", 200, "y", 200, "z", 0)),
                            map("x", 100, "y", 0, "z", 170, "lookAt", map("x", 200, "y", 200, "z", 0)));
                } else {
                    keyframes = list(
                            map("x", 0, "y", 0, "z", 170, "yaw", 0, "pitch", 0),
                            map("x", 100, "y", 0, "z", 170, "yaw", 0, "pitch", 0));
                }
                return map("keyframes", keyframes, "speed", 2.0, "framesDir",
                        tempDir.resolve("frames").toString());
            case "render_photo": return map("width", 20, "height", 20, "quality", "low", "x", 100, "y", 200, "z", 170);
            case "set_camera":
                Map<String, Object> camera = map("mode", "observer", "x", 100, "y", 500, "z", 170);
                if (parameter.path.startsWith("lookAt.")) {
                    camera.put("lookAt", map("x", 200, "y", 200, "z", 0));
                }
                return camera;
            default: throw new IllegalArgumentException("Нужен рабочий запрос новой команды: " + parameter.command);
        }
    }

    private static Map<String, Object> shapeRequest(String path) {
        if (path.startsWith("operandA.") || path.startsWith("operandB.")) {
            return CentimeterShapeScenario.csgRequest(path);
        }
        switch (path) {
            case "radius": return map("mode", "sphere", "radius", 20, "divisions", 8);
            case "radiusBottom": case "radiusTop":
                return map("mode", "cone", "radiusBottom", 20, "radiusTop", 5, "height", 30, "divisions", 8);
            case "outerRadius": case "innerRadius":
                return map("mode", "pipe", "outerRadius", 30, "innerRadius", 10, "height", 30, "divisions", 8);
            case "majorRadius": case "minorRadius":
                return map("mode", "torus", "majorRadius", 30, "minorRadius", 5, "majorDivisions", 8, "minorDivisions", 8);
            default:
                if (path.startsWith("polygon")) {
                    return map("mode", "extrude", "height", 30, "polygon", list(
                            list(0, 0), list(100, 0), list(100, 50), list(0, 50)));
                }
                if (path.startsWith("uvs") || "textureWidth".equals(path) || "textureHeight".equals(path)) {
                    return map("mode", "mesh", "vertices", list(list(0, 0, 0), list(30, 0, 0),
                                    list(0, 30, 0), list(0, 0, 30)),
                            "triangles", list(list(0, 2, 1), list(0, 1, 3), list(0, 3, 2), list(1, 2, 3)),
                            "uvs", list(list(0, 0), list(30, 0), list(0, 30), list(30, 30)),
                            "texture", tempDir.resolve("texture.png").toAbsolutePath().toString(),
                            "textureWidth", 100, "textureHeight", 100);
                }
                if (path.startsWith("vertices") || "wallThickness".equals(path)) {
                    return map("mode", "mesh", "vertices", list(list(0, 0, 0), list(30, 0, 0),
                                    list(0, 30, 0), list(0, 0, 30)),
                            "triangles", list(list(0, 2, 1), list(0, 1, 3), list(0, 3, 2), list(1, 2, 3)),
                            "wallThickness", 2);
                }
                return map("mode", "box", "width", 50, "depth", 40, "height", 30, "x", 100, "y", 100, "elevation", 5);
        }
    }

    private static final class Outcome {
        final boolean error;
        final String message;
        final String before;
        final String after;
        final List<String> changes;

        Outcome(Map<String, Object> result, boolean inBatch, String before, String after, List<String> changes) {
            this.before = before;
            this.after = after;
            this.changes = changes;
            if (inBatch) {
                assertEquals(Boolean.FALSE, result.get("isError"), "Пакет должен вернуть результаты: " + text(result));
                List<Map<String, Object>> entries = batchResults(result);
                assertEquals(1, entries.size());
                error = "error".equals(entries.get(0).get("status"));
                message = String.valueOf(entries.get(0).get(error ? "message" : "data"));
            } else {
                assertTrue(result.get("isError") instanceof Boolean, result.toString());
                error = Boolean.TRUE.equals(result.get("isError"));
                message = text(result);
            }
        }
    }

    private static List<Parameter> centimeterParameters() {
        List<Parameter> result = new ArrayList<>();
        for (Map.Entry<String, CommandHandler> entry : registry().getHandlers().entrySet()) {
            assertTrue(entry.getValue() instanceof CommandDescriptor, "У команды нет схемы: " + entry.getKey());
            walk(entry.getKey(), "", ((CommandDescriptor) entry.getValue()).getSchema(), false, result);
        }
        result.sort((a, b) -> a.toString().compareTo(b.toString()));
        return result;
    }

    /** Единица в описании массива относится к его числовым элементам на любой глубине. */
    @SuppressWarnings("unchecked")
    private static void walk(String command, String path, Map<String, Object> schema,
                             boolean inheritedCentimeters, List<Parameter> result) {
        boolean centimeters = inheritedCentimeters
                || CENTIMETERS.matcher(String.valueOf(schema.get("description"))).find();
        Object type = schema.get("type");
        List<?> types = type instanceof List ? (List<?>) type : Arrays.asList(type);
        if (centimeters && (types.contains("number") || types.contains("integer"))) {
            result.add(new Parameter(command, path));
        }
        Object properties = schema.get("properties");
        if (properties instanceof Map) {
            for (Map.Entry<String, Object> property : ((Map<String, Object>) properties).entrySet()) {
                walk(command, path.isEmpty() ? property.getKey() : path + "." + property.getKey(),
                        (Map<String, Object>) property.getValue(), centimeters, result);
            }
        }
        Object items = schema.get("items");
        if (items instanceof Map) {
            Object min = schema.get("minItems");
            Object max = schema.get("maxItems");
            if (min instanceof Number && min.equals(max) && ((Number) min).intValue() <= 4) {
                for (int i = 0; i < ((Number) min).intValue(); i++) {
                    walk(command, path + "[" + i + "]", (Map<String, Object>) items, centimeters, result);
                }
            } else {
                walk(command, path + "[]", (Map<String, Object>) items, centimeters, result);
            }
        }
    }

    private static void add(Set<String> names, String command, String... paths) {
        for (String path : paths) {
            names.add(command + "." + path);
        }
    }

    static final class Parameter {
        final String command;
        final String path;

        Parameter(String command, String path) {
            this.command = command;
            this.path = path;
        }

        String name() {
            if (path.startsWith("operandA.") || path.startsWith("operandB.")) {
                return path;
            }
            String[] parts = path.split("\\.");
            return parts[parts.length - 1].replaceAll("\\[.*", "");
        }

        @SuppressWarnings("unchecked")
        void set(Map<String, Object> arguments, double value) {
            List<Object> parts = new ArrayList<>();
            Matcher matcher = PATH_PART.matcher(path);
            while (matcher.find()) {
                parts.add(matcher.group(1) != null ? matcher.group(1)
                        : matcher.group(2).isEmpty() ? -1 : Integer.parseInt(matcher.group(2)));
            }
            Object container = arguments;
            for (int i = 0; i < parts.size(); i++) {
                Object part = parts.get(i);
                boolean last = i == parts.size() - 1;
                if (part instanceof String) {
                    Map<String, Object> object = (Map<String, Object>) container;
                    if (last) { object.put((String) part, value); }
                    else { container = object.get(part); }
                } else {
                    List<Object> array = (List<Object>) container;
                    int index = (Integer) part == -1 ? array.size() - 1 : (Integer) part;
                    if (last) { array.set(index, value); }
                    else { container = array.get(index); }
                }
            }
        }

        @Override public String toString() { return command + "." + path; }
    }
}
