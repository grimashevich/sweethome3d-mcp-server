package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.Room;
import com.eteks.sweethome3d.model.Wall;
import com.eteks.sweethome3d.viewcontroller.ExportableView;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandDescriptor;
import com.sh3d.mcp.command.CommandHandler;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.http.McpRequestHandler;
import com.sh3d.mcp.plugin.SH3DMcpPlugin;
import com.sh3d.mcp.protocol.JsonUtil;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Строковые параметры принимают только строки.
 * <ul>
 *   <li>Свойство верхнего уровня, объявленное в схеме команды {@code "type": "string"} (в том числе
 *       перечисление) или {@code "type": ["string", "null"]}, со значением не-строкой — числом, булевым,
 *       объектом, массивом — команда отклоняет ошибкой {@code Invalid parameter '<имя>': expected string,
 *       got <json-тип>} ({@code number} / {@code boolean} / {@code object} / {@code array}) до выполнения
 *       обработчика: сцена не меняется. {@code null} — как сейчас: параметр считается отсутствующим, у
 *       nullable-свойства — прежний смысл («сбросить»). Цвет-число — ошибка типа, а не формата цвета; строка
 *       с неверным цветом — прежняя ошибка формата.</li>
 *   <li>Числовые параметры не меняются: число строкой ({@code "12"}) принимается; булевы — как сейчас.</li>
 *   <li>То же для подкоманд {@code batch_commands}: подкоманда проверяется по схеме своей команды; ошибка
 *       подкоманды — по правилам пакета (запись {@code status: "error"} с текстом ошибки, остальные подкоманды
 *       выполняются, сам пакет отвечает успехом).</li>
 * </ul>
 *
 * <p>Перечень строится по схемам всех команд реестра {@code SH3DMcpPlugin.createCommandRegistry()}: каждое
 * строковое свойство каждой команды получает число в запросе, который в остальном правилен (обязательные
 * параметры заданы, объекты есть в сцене {@link EverythingScene}). Запросы идут через {@code tools/call}
 * обработчика MCP, как от клиента: проверяется поведение, наблюдаемое клиентом.
 *
 * <p>Команды, пишущие или читающие файлы ({@link #FILE_COMMANDS}), исполняются с мостом к сцене, который
 * отказывает при любом обращении: проверка обязана сработать до обработчика, а нынешний код, приняв
 * {@code 123} за путь, иначе оставил бы файл в рабочем каталоге.
 */
class StringParametersStrictTest {

    /** Текст ошибки при неверном типе строкового параметра. */
    private static String expectedError(String parameter, String jsonType) {
        return "Invalid parameter '" + parameter + "': expected string, got " + jsonType;
    }

    /** Команды, которые пишут или читают файлы, — их обработчик не должен дойти до сцены и диска. */
    private static final Set<String> FILE_COMMANDS = new TreeSet<>(Arrays.asList(
            "render_photo", "load_home", "save_home", "export_plan_image", "export_svg", "export_to_obj",
            "generate_shape", "export_video"));

    /**
     * Правильный запрос команды; {@code $wall} и т. п. — объекты {@link EverythingScene}. Проверяемое
     * свойство ставится поверх (заменяя значение, если оно здесь есть).
     */
    private static final Map<String, Map<String, Object>> BASE = new HashMap<>();

    /** Запрос для отдельного свойства, когда у команды оно имеет смысл только в своём режиме. */
    private static final Map<String, Map<String, Object>> BASE_FOR_PARAMETER = new HashMap<>();

    static {
        BASE.put("add_label", map("text", "Note", "x", 10.0, "y", 10.0, "fontSize", 12.0, "alignment", "LEFT"));
        BASE.put("add_level", map("name", "Upper", "elevation", 300.0));
        BASE.put("apply_texture", map("targetType", "wall", "targetId", "$wall", "surface", "left",
                "textureName", EverythingScene.TEXTURE, "textureCategory", "Walls"));
        BASE.put("connect_walls", map("wall1Id", "$wall", "wall2Id", "$otherWall", "wall1End", "end",
                "wall2End", "start"));
        BASE.put("create_room_polygon", map("points", list(map("x", 0.0, "y", 0.0), map("x", 100.0, "y", 0.0),
                map("x", 100.0, "y", 100.0)), "name", "Hall"));
        BASE.put("delete_dimension_line", map("id", "$dimensionLine"));
        BASE.put("delete_furniture", map("id", "$table"));
        BASE.put("delete_label", map("id", "$label"));
        BASE.put("delete_room", map("id", "$room"));
        BASE.put("delete_wall", map("id", "$wall"));
        BASE.put("generate_shape", map("mode", "box", "width", 50.0, "depth", 40.0, "height", 30.0, "name", "Box"));
        BASE_FOR_PARAMETER.put("generate_shape.taper", map("mode", "wedge", "width", 50.0, "depth", 40.0,
                "height", 30.0, "taper", "x"));
        BASE_FOR_PARAMETER.put("generate_shape.operation", map("mode", "csg", "operation", "subtract",
                "operandA", map("mode", "box", "width", 100.0, "depth", 100.0, "height", 50.0),
                "operandB", map("mode", "cylinder", "radius", 20.0, "height", 60.0)));
        BASE.put("modify_dimension_line", map("id", "$dimensionLine", "offset", 10.0));
        BASE.put("modify_furniture", map("id", "$table", "x", 50.0, "name", "Renamed"));
        BASE_FOR_PARAMETER.put("modify_furniture.sashPreset", map("id", "$door", "sashPreset", "single_left"));
        BASE.put("modify_label", map("id", "$label", "x", 5.0, "text", "Hall 2", "alignment", "LEFT"));
        BASE.put("modify_room", map("id", "$room", "floorVisible", true, "name", "Living 2"));
        BASE.put("modify_wall", map("id", "$wall", "height", 260.0));
        BASE.put("place_door_or_window", map("wallId", "$wall", "name", EverythingScene.DOOR,
                "sashPreset", "single_left"));
        BASE_FOR_PARAMETER.put("place_door_or_window.catalogId", map("wallId", "$wall", "catalogId", "test#door"));
        BASE.put("place_furniture", map("x", 100.0, "y", 120.0, "name", EverythingScene.CHAIR));
        BASE_FOR_PARAMETER.put("place_furniture.catalogId", map("x", 100.0, "y", 120.0, "catalogId", "test#chair"));
        BASE.put("set_camera", map("mode", "observer"));
        BASE_FOR_PARAMETER.put("render_photo.focusOn", map("view", "overhead"));
        BASE_FOR_PARAMETER.put("set_environment.groundTextureCategory", map("groundTexture", EverythingScene.TEXTURE));
        BASE_FOR_PARAMETER.put("set_environment.skyTextureCategory", map("skyTexture", EverythingScene.TEXTURE));
        BASE.put("group_furniture", map("ids", list("$table", "$door"), "name", "Group"));
    }

    /**
     * Строковые свойства схем на 2026-10-22 (база 1.2.0). Перечень по схемам обязан их содержать: если
     * схема перестанет объявлять свойство строкой, проверка не должна выпасть из набора молча.
     */
    private static final List<String> KNOWN_STRING_PARAMETERS = Arrays.asList(
            "add_label.alignment", "add_label.text", "add_level.name",
            "apply_texture.surface", "apply_texture.targetId", "apply_texture.targetType",
            "apply_texture.textureCategory", "checkpoint.description",
            "connect_walls.wall1End", "connect_walls.wall1Id", "connect_walls.wall2End", "connect_walls.wall2Id",
            "create_room_polygon.name", "delete_dimension_line.id", "delete_furniture.id", "delete_label.id",
            "delete_level.id", "delete_room.id", "delete_wall.id", "export_plan_image.filePath",
            "export_svg.filePath", "export_to_obj.filePath", "generate_shape.mode", "generate_shape.name",
            "generate_shape.operation", "generate_shape.taper", "group_furniture.name",
            "list_furniture_catalog.category", "list_furniture_catalog.query", "list_furniture_catalog.type",
            "list_textures_catalog.category", "list_textures_catalog.query", "load_home.filePath",
            "modify_dimension_line.id", "modify_furniture.id", "modify_furniture.name",
            "modify_furniture.sashPreset", "modify_label.alignment", "modify_label.id", "modify_label.text",
            "modify_room.id", "modify_room.name", "modify_wall.id", "place_door_or_window.catalogId",
            "place_door_or_window.name", "place_door_or_window.sashPreset", "place_door_or_window.wallId",
            "place_furniture.catalogId", "place_furniture.name", "render_photo.filePath", "render_photo.focusOn",
            "render_photo.format", "render_photo.quality", "render_photo.view", "save_home.filePath",
            "set_camera.mode", "set_camera.name", "set_camera.target", "set_environment.ceilingLightColor",
            "set_environment.drawingMode", "set_environment.groundColor", "set_environment.groundTextureCategory",
            "set_environment.lightColor", "set_environment.skyColor", "set_environment.skyTextureCategory",
            "set_selected_level.id", "store_camera.name", "ungroup_furniture.id",
            // "type": ["string", "null"]
            "add_label.color", "add_label.outlineColor", "apply_texture.textureName",
            "create_room_polygon.ceilingColor", "create_room_polygon.floorColor", "modify_furniture.color",
            "modify_label.color", "modify_label.outlineColor", "modify_room.ceilingColor", "modify_room.floorColor",
            "modify_wall.color", "modify_wall.leftSideColor", "modify_wall.rightSideColor", "modify_wall.topColor",
            "set_environment.groundTexture", "set_environment.skyTexture");

    // ==================== Число в строковом параметре ====================

    static Stream<Arguments> stringParameters() {
        return stringParameterNames().stream()
                .map(name -> Arguments.of(name.substring(0, name.indexOf('.')), name.substring(name.indexOf('.') + 1)));
    }

    @ParameterizedTest(name = "{0}.{1} = 123")
    @MethodSource("stringParameters")
    void numberInAStringParameterIsRejectedBeforeTheCommandRuns(String command, String parameter) {
        Outcome outcome = call(command, parameter, 123, false);

        assertRejectedWithTypeError(outcome, command, parameter, "number");
    }

    /** Перечень по схемам не пуст и не потерял ни одного известного строкового свойства. */
    @Test
    void everyKnownStringParameterIsInTheMatrix() {
        List<String> missing = new ArrayList<>(KNOWN_STRING_PARAMETERS);
        missing.removeAll(stringParameterNames());
        assertEquals(Collections.emptyList(), missing,
                "these parameters are no longer declared as strings in the command schemas");
    }

    // ==================== Булево, объект, массив ====================

    @Test
    void booleanInAStringParameterIsRejected() {
        Outcome outcome = call("list_textures_catalog", "query", true, false);

        assertRejectedWithTypeError(outcome, "list_textures_catalog", "query", "boolean");
    }

    @Test
    void objectInAStringParameterIsRejected() {
        Outcome outcome = call("add_label", "text", map("value", "Note"), false);

        assertRejectedWithTypeError(outcome, "add_label", "text", "object");
    }

    @Test
    void arrayInAStringParameterIsRejected() {
        Outcome outcome = call("modify_furniture", "name", list("Renamed"), false);

        assertRejectedWithTypeError(outcome, "modify_furniture", "name", "array");
    }

    // ==================== Сцена не меняется ====================

    /** Сейчас: {@code x} применяется, имя становится {@code "42"}. */
    @Test
    void modifyFurnitureWithANumericNameLeavesTheOtherChangesUnapplied() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        String before = ModelDump.of(scene.home);

        Map<String, Object> result = mcp.call("modify_furniture",
                map("id", scene.table.getId(), "x", 100.0, "y", 100.0, "name", 42));

        assertToolError(result, expectedError("name", "number"));
        assertEquals("", ModelDump.diff(before, ModelDump.of(scene.home)),
                "a rejected modify_furniture must leave the scene as it was");
        assertEquals(200f, scene.table.getX(), 0f);
        assertEquals("Table", scene.table.getName());
    }

    /** Имя комнаты читается последним, после других свойств: проверка после них изменила бы сцену частично. */
    @Test
    void modifyRoomWithANumericNameLeavesTheOtherChangesUnapplied() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        String before = ModelDump.of(scene.home);

        Map<String, Object> result = mcp.call("modify_room", map("id", scene.room.getId(),
                "floorVisible", false, "ceilingVisible", false, "areaVisible", true, "floorShininess", 0.5,
                "name", 5));

        assertToolError(result, expectedError("name", "number"));
        assertEquals("", ModelDump.diff(before, ModelDump.of(scene.home)),
                "a rejected modify_room must leave the scene as it was");
        assertTrue(scene.room.isFloorVisible());
        assertEquals("Living", scene.room.getName());
    }

    @Test
    void createRoomWithANumericNameAddsNoRoom() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        List<Room> roomsBefore = new ArrayList<>(scene.home.getRooms());

        Map<String, Object> result = mcp.call("create_room_polygon", map("points",
                list(map("x", 0.0, "y", 0.0), map("x", 100.0, "y", 0.0), map("x", 100.0, "y", 100.0)),
                "name", 7));

        assertToolError(result, expectedError("name", "number"));
        assertEquals(roomsBefore, new ArrayList<>(scene.home.getRooms()), "a rejected create_room_polygon must add no room");
    }

    @Test
    void addLabelWithANumericTextAddsNoLabel() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        List<Label> labelsBefore = new ArrayList<>(scene.home.getLabels());

        Map<String, Object> result = mcp.call("add_label", map("text", 123, "x", 10.0, "y", 10.0));

        assertToolError(result, expectedError("text", "number"));
        assertEquals(labelsBefore, new ArrayList<>(scene.home.getLabels()), "a rejected add_label must add no label");
    }

    // ==================== Что принимается и сейчас ====================

    @Test
    void stringOfDigitsInAStringParameterIsStillAccepted() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);

        Map<String, Object> result = mcp.call("list_textures_catalog", map("query", "123"));

        assertToolOk(result);
        assertEquals(Collections.emptyList(), data(result).get("textures"), "no texture is named like '123'");
    }

    @Test
    void stringParameterStillFindsByText() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);

        Map<String, Object> result = mcp.call("list_textures_catalog", map("query", EverythingScene.TEXTURE));

        assertToolOk(result);
        assertEquals(1, ((List<?>) data(result).get("textures")).size(), String.valueOf(data(result)));
    }

    /** {@code null} — как отсутствие параметра. */
    @Test
    void nullInAStringParameterIsStillTreatedAsAbsent() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);

        Map<String, Object> withNull = mcp.call("list_textures_catalog", map("query", null));
        Map<String, Object> without = mcp.call("list_textures_catalog", map());

        assertToolOk(withNull);
        assertEquals(data(without).get("textures"), data(withNull).get("textures"));
    }

    @Test
    void nullNameInModifyFurnitureStillKeepsTheName() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);

        Map<String, Object> result = mcp.call("modify_furniture", map("id", scene.table.getId(), "x", 120.0,
                "name", null));

        assertToolOk(result);
        assertEquals(120f, scene.table.getX(), 0f);
        assertEquals("Table", scene.table.getName());
    }

    /** У nullable-свойства {@code null} — по-прежнему «сбросить». */
    @Test
    void nullColorStillClearsTheColor() {
        EverythingScene scene = new EverythingScene();
        scene.wall.setLeftSideColor(0xFF0000);
        Mcp mcp = new Mcp(scene.accessor);

        Map<String, Object> result = mcp.call("modify_wall", map("id", scene.wall.getId(), "leftSideColor", null));

        assertToolOk(result);
        assertNull(scene.wall.getLeftSideColor());
    }

    /** Цвет-число — ошибка типа (проверка типа раньше разбора цвета), а не «Invalid … format». */
    @Test
    void numericColorIsATypeErrorNotAFormatError() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        String before = ModelDump.of(scene.home);

        Map<String, Object> result = mcp.call("modify_wall", map("id", scene.wall.getId(), "height", 300.0,
                "leftSideColor", 16711680));

        assertToolError(result, expectedError("leftSideColor", "number"));
        assertFalse(text(result).contains("format"), "a number is a type error, not a color format error: "
                + text(result));
        assertEquals("", ModelDump.diff(before, ModelDump.of(scene.home)));
    }

    /** Строка с неверным цветом — прежняя ошибка формата цвета. */
    @Test
    void malformedColorStringStillGivesTheColorFormatError() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        String before = ModelDump.of(scene.home);

        Map<String, Object> wall = mcp.call("modify_wall", map("id", scene.wall.getId(), "leftSideColor", "nonsense"));
        Map<String, Object> environment = mcp.call("set_environment", map("groundColor", "nonsense"));

        assertToolError(wall, "Invalid leftSideColor format: 'nonsense'. Expected '#RRGGBB'");
        assertToolError(environment, "Invalid groundColor format: 'nonsense'. Expected '#RRGGBB'");
        assertEquals("", ModelDump.diff(before, ModelDump.of(scene.home)));
    }

    /** Число строкой в числовом параметре по-прежнему принимается. */
    @Test
    void numberAsAStringInANumericParameterIsStillAccepted() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        List<Wall> wallsBefore = new ArrayList<>(scene.home.getWalls());

        Map<String, Object> result = mcp.call("create_wall",
                map("xStart", "0", "yStart", "300", "xEnd", "250.5", "yEnd", "300", "thickness", "12"));

        assertToolOk(result);
        List<Wall> added = new ArrayList<>(scene.home.getWalls());
        added.removeAll(wallsBefore);
        assertEquals(1, added.size());
        assertEquals(250.5f, added.get(0).getXEnd(), 0f);
        assertEquals(12f, added.get(0).getThickness(), 0f);
    }

    @Test
    void numberAsAStringInAModifyCommandIsStillAccepted() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);

        Map<String, Object> result = mcp.call("modify_furniture", map("id", scene.table.getId(), "x", "12",
                "name", "Desk"));

        assertToolOk(result);
        assertEquals(12f, scene.table.getX(), 0f);
        assertEquals("Desk", scene.table.getName());
    }

    // ==================== Подкоманды batch_commands ====================

    @ParameterizedTest(name = "batch: {0}.{1} = 123")
    @MethodSource("stringParameters")
    void numberInAStringParameterOfABatchSubcommandIsRejected(String command, String parameter) {
        Outcome outcome = call(command, parameter, 123, true);

        assertTrue(outcome.batchResult != null, "batch_commands must still answer with per-command results, "
                + "got: " + outcome.message);
        assertEquals("error", outcome.batchResult.get("status"), "batch subcommand " + command + " with "
                + parameter + " = 123 must fail, got: " + outcome.batchResult);
        String message = String.valueOf(outcome.batchResult.get("message"));
        assertTrue(message.contains(expectedError(parameter, "number")),
                "the subcommand error must be '" + expectedError(parameter, "number") + "', got: " + message);
        if (outcome.before != null) {
            assertEquals("", ModelDump.diff(outcome.before, outcome.after), "a rejected subcommand "
                    + command + " must not change the scene");
        }
    }

    /** Ошибка одной подкоманды не останавливает пакет: следующая выполняется (правила пакета). */
    @Test
    void rejectedSubcommandDoesNotStopTheBatch() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);
        List<Label> labelsBefore = new ArrayList<>(scene.home.getLabels());

        Map<String, Object> result = mcp.call("batch_commands", map("commands", list(
                map("action", "add_label", "params", map("text", 123, "x", 10.0, "y", 10.0)),
                map("action", "add_label", "params", map("text", "Kept", "x", 20.0, "y", 20.0)))));

        assertToolOk(result);
        Map<String, Object> data = data(result);
        assertEquals(2, ((Number) data.get("total")).intValue());
        assertEquals(1, ((Number) data.get("succeeded")).intValue(), String.valueOf(data));
        assertEquals(1, ((Number) data.get("failed")).intValue(), String.valueOf(data));
        List<Map<String, Object>> results = results(data);
        assertEquals("error", results.get(0).get("status"));
        assertTrue(String.valueOf(results.get(0).get("message")).contains(expectedError("text", "number")),
                String.valueOf(results.get(0)));
        assertEquals("ok", results.get(1).get("status"), String.valueOf(results.get(1)));
        List<Label> added = new ArrayList<>(scene.home.getLabels());
        added.removeAll(labelsBefore);
        assertEquals(1, added.size(), "only the valid subcommand adds a label");
        assertEquals("Kept", added.get(0).getText());
    }

    @Test
    void batchSubcommandWithANumberAsAStringInANumericParameterStillRuns() {
        EverythingScene scene = new EverythingScene();
        Mcp mcp = new Mcp(scene.accessor);

        Map<String, Object> result = mcp.call("batch_commands", map("commands", list(
                map("action", "modify_furniture", "params", map("id", scene.table.getId(), "x", "33")))));

        assertToolOk(result);
        assertEquals("ok", results(data(result)).get(0).get("status"), String.valueOf(data(result)));
        assertEquals(33f, scene.table.getX(), 0f);
    }

    // ==================== Исполнение ====================

    private static final class Outcome {
        boolean error;
        String message;
        Map<String, Object> batchResult;
        String before;
        String after;
    }

    /**
     * Вызывает {@code command} с правильным запросом, в котором {@code parameter} = {@code value}, напрямую или
     * единственной подкомандой {@code batch_commands}.
     */
    private Outcome call(String command, String parameter, Object value, boolean inBatch) {
        boolean fileCommand = FILE_COMMANDS.contains(command);
        EverythingScene scene = new EverythingScene();
        HomeAccessor accessor = fileCommand ? refusingAccessor() : scene.accessor;
        Map<String, Object> args = request(command, parameter, scene);
        args.put(parameter, value);

        Outcome outcome = new Outcome();
        outcome.before = fileCommand ? null : ModelDump.of(scene.home);
        Mcp mcp = new Mcp(accessor);
        Map<String, Object> result;
        try {
            result = inBatch
                    ? mcp.call("batch_commands", map("commands", list(map("action", command, "params", args))))
                    : mcp.call(command, args);
        } catch (LinkageError e) {
            // Сейчас generate_shape доходит до Java 3D, которой в тестах нет: обработчик начался
            outcome.message = "the command handler ran and failed: " + e;
            return outcome;
        }
        outcome.after = fileCommand ? null : ModelDump.of(scene.home);
        outcome.error = Boolean.TRUE.equals(result.get("isError"));
        outcome.message = text(result);
        if (inBatch && !outcome.error) {
            List<Map<String, Object>> results = results(data(result));
            outcome.batchResult = results.isEmpty() ? null : results.get(0);
        }
        return outcome;
    }

    private static void assertRejectedWithTypeError(Outcome outcome, String command, String parameter,
                                                    String jsonType) {
        String expected = expectedError(parameter, jsonType);
        assertTrue(outcome.error, "" + command + " with a " + jsonType + " in string parameter '" + parameter
                + "' must be rejected, got: " + outcome.message);
        assertNotNull(outcome.message);
        assertTrue(outcome.message.contains(expected),
                "the error must be '" + expected + "', got: " + outcome.message);
        assertFalse(outcome.message.startsWith("Internal error"),
                "a wrong parameter type is the caller's error, not an internal one: " + outcome.message);
        if (outcome.before != null) {
            assertEquals("", ModelDump.diff(outcome.before, outcome.after),
                    "a rejected " + command + " must not change the scene");
        }
    }

    private static Map<String, Object> request(String command, String parameter, EverythingScene scene) {
        Map<String, Object> base = BASE_FOR_PARAMETER.get(command + "." + parameter);
        if (base == null) {
            base = BASE.getOrDefault(command, Collections.emptyMap());
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> copy = (Map<String, Object>) resolve(deepCopy(base), scene);
        return copy;
    }

    /** Мост, отказывающий при любом обращении: обработчик команды, пишущей файлы, не должен начаться. */
    private static HomeAccessor refusingAccessor() {
        return mock(HomeAccessor.class, invocation -> {
            throw new IllegalStateException("test: the command handler ran and used the home accessor ("
                    + invocation.getMethod().getName() + ")");
        });
    }

    // ==================== Перечень по схемам ====================

    private static CommandRegistry registry(ExportableView planView) {
        try {
            Method method = SH3DMcpPlugin.class.getDeclaredMethod("createCommandRegistry", ExportableView.class);
            method.setAccessible(true);
            return (CommandRegistry) method.invoke(new SH3DMcpPlugin(), planView);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("cannot build the plugin's command registry", e);
        }
    }

    /** {@code команда.свойство} для каждого свойства схемы с {@code "type": "string"} или {@code ["string", "null"]}. */
    @SuppressWarnings("unchecked")
    private static List<String> stringParameterNames() {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, CommandHandler> entry : registry(null).getHandlers().entrySet()) {
            if (!(entry.getValue() instanceof CommandDescriptor)) {
                continue;
            }
            Map<String, Object> schema = ((CommandDescriptor) entry.getValue()).getSchema();
            Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
            if (properties == null) {
                continue;
            }
            for (Map.Entry<String, Object> property : properties.entrySet()) {
                Object type = ((Map<String, Object>) property.getValue()).get("type");
                if ("string".equals(type) || (type instanceof List && ((List<?>) type).contains("string"))) {
                    names.add(entry.getKey() + "." + property.getKey());
                }
            }
        }
        Collections.sort(names);
        return names;
    }

    // ==================== Клиент MCP ====================

    /** {@code tools/call} через {@link McpRequestHandler} над реестром плагина, как от клиента. */
    private static final class Mcp {
        private final McpRequestHandler handler;
        private final String session;
        private int nextId = 1;

        Mcp(HomeAccessor accessor) {
            handler = new McpRequestHandler(registry(null), accessor);
            Exchange init = post("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"2025-03-26\"}}", null);
            session = init.responseHeaders.getFirst("Mcp-Session-Id");
            assertNotNull(session, "initialize must open a session: " + init.body());
        }

        /** Результат {@code tools/call} ({@code result}: {@code isError}, {@code content}). */
        @SuppressWarnings("unchecked")
        Map<String, Object> call(String tool, Map<String, Object> arguments) {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("name", tool);
            params.put("arguments", arguments);
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("jsonrpc", "2.0");
            envelope.put("id", nextId++);
            envelope.put("method", "tools/call");
            envelope.put("params", params);
            Exchange exchange = post(JsonUtil.serialize(envelope), session);
            Map<String, Object> reply = (Map<String, Object>) JsonUtil.parse(exchange.body());
            Object result = reply.get("result");
            assertTrue(result instanceof Map, "tools/call " + tool + " must return a result: " + exchange.body());
            return (Map<String, Object>) result;
        }

        private Exchange post(String body, String sessionId) {
            Exchange exchange = new Exchange(body, sessionId);
            try {
                handler.handle(exchange.mock);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            return exchange;
        }
    }

    /** Поддельный обмен HTTP: тело запроса, заголовки и тело ответа. */
    private static final class Exchange {
        final HttpExchange mock = mock(HttpExchange.class);
        final Headers responseHeaders = new Headers();
        final ByteArrayOutputStream response = new ByteArrayOutputStream();

        Exchange(String body, String sessionId) {
            Headers requestHeaders = new Headers();
            if (sessionId != null) {
                requestHeaders.set("Mcp-Session-Id", sessionId);
            }
            when(mock.getRequestMethod()).thenReturn("POST");
            when(mock.getRequestHeaders()).thenReturn(requestHeaders);
            when(mock.getResponseHeaders()).thenReturn(responseHeaders);
            when(mock.getRequestBody()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            when(mock.getResponseBody()).thenReturn(response);
            try {
                doAnswer(invocation -> null).when(mock).sendResponseHeaders(anyInt(), anyLong());
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        }

        String body() {
            return new String(response.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    // ==================== Ответы ====================

    @SuppressWarnings("unchecked")
    private static String text(Map<String, Object> result) {
        Object content = result.get("content");
        if (content instanceof List) {
            for (Object block : (List<Object>) content) {
                if (block instanceof Map && "text".equals(((Map<String, Object>) block).get("type"))) {
                    Object text = ((Map<String, Object>) block).get("text");
                    return text != null ? text.toString() : null;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> data(Map<String, Object> result) {
        Object parsed = JsonUtil.parse(text(result));
        assertTrue(parsed instanceof Map, "the tool result must be a JSON object: " + text(result));
        return (Map<String, Object>) parsed;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> results(Map<String, Object> batchData) {
        Object results = batchData.get("results");
        assertTrue(results instanceof List, "batch_commands must report 'results': " + batchData);
        return (List<Map<String, Object>>) results;
    }

    private static void assertToolError(Map<String, Object> result, String expected) {
        assertEquals(Boolean.TRUE, result.get("isError"), "expected an error, got: " + text(result));
        String message = text(result);
        assertNotNull(message);
        assertTrue(message.contains(expected), "the error must be '" + expected + "', got: " + message);
    }

    private static void assertToolOk(Map<String, Object> result) {
        assertEquals(Boolean.FALSE, result.get("isError"), "expected success, got: " + text(result));
    }

    // ==================== Запросы ====================

    private static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    private static List<Object> list(Object... items) {
        return new ArrayList<>(Arrays.asList(items));
    }

    /** Заменяет {@code $wall}, {@code $table}… на идентификаторы объектов сцены. */
    @SuppressWarnings("unchecked")
    private static Object resolve(Object value, EverythingScene scene) {
        if (value instanceof Map) {
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) value).entrySet()) {
                entry.setValue(resolve(entry.getValue(), scene));
            }
            return value;
        }
        if (value instanceof List) {
            List<Object> list = (List<Object>) value;
            for (int i = 0; i < list.size(); i++) {
                list.set(i, resolve(list.get(i), scene));
            }
            return list;
        }
        if (!(value instanceof String) || !((String) value).startsWith("$")) {
            return value;
        }
        Map<String, String> ids = new HashMap<>();
        ids.put("$wall", scene.wall.getId());
        ids.put("$otherWall", scene.otherWall.getId());
        ids.put("$table", scene.table.getId());
        ids.put("$door", scene.door.getId());
        ids.put("$room", scene.room.getId());
        ids.put("$label", scene.label.getId());
        ids.put("$dimensionLine", scene.dimensionLine.getId());
        String id = ids.get(value);
        assertNotNull(id, "unknown placeholder " + value);
        return id;
    }

    @SuppressWarnings("unchecked")
    private static Object deepCopy(Object value) {
        if (value instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) value).entrySet()) {
                copy.put(entry.getKey(), deepCopy(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            return ((List<Object>) value).stream().map(StringParametersStrictTest::deepCopy)
                    .collect(Collectors.toCollection(ArrayList::new));
        }
        return value;
    }
}
