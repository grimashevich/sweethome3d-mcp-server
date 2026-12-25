package com.sh3d.mcp.command.handler;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.sh3d.mcp.command.handler.InputContractTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** Вложенные операнды CSG соблюдают тот же предел сантиметров, что и остальные входы. */
class CsgOperandLimitTest {
    private static final Pattern CENTIMETERS = Pattern.compile("(?i)(?<![a-z])(?:cm|centimeters)(?![a-z])");
    private static final Pattern LIMIT_TOKEN = Pattern.compile("(?<![\\d.])100000(?:\\.0+)?(?![\\d.Ee])");
    private static final List<String> CENTIMETER_FIELDS = Arrays.asList(
            "width", "depth", "height", "radius", "offsetX", "offsetY", "offsetZ");

    static Stream<Arguments> oversizedOperands() {
        return Stream.of(false, true).flatMap(inBatch -> Stream.of(
                Arguments.of("operandA.width", 1e17, inBatch),
                Arguments.of("operandB.offsetX", -100001.0, inBatch)));
    }

    static Stream<Arguments> validOperands() {
        return Stream.of("operandA", "operandB").flatMap(operand -> CENTIMETER_FIELDS.stream()
                .flatMap(field -> Stream.of(false, true)
                        .map(inBatch -> Arguments.of(operand + "." + field, inBatch))));
    }

    @ParameterizedTest(name = "Схема {0}")
    @ValueSource(strings = {"operandA", "operandB"})
    void schemaDeclaresOperandFieldsAndUnits(String operand) {
        Map<String, Object> properties = object(new GenerateShapeHandler().getSchema().get("properties"),
                "Свойства generate_shape");
        Map<String, Object> definition = object(properties.get(operand), operand);
        assertEquals("object", definition.get("type"), operand);
        Map<String, Object> fields = object(definition.get("properties"),
                operand + " должен объявлять вложенные свойства");

        Map<String, Object> mode = object(fields.get("mode"), operand + ".mode");
        assertEquals("string", mode.get("type"), operand + ".mode");
        List<?> modes = assertInstanceOf(List.class, mode.get("enum"), operand + ".mode.enum");
        assertEquals(Set.of("box", "sphere", "cylinder", "hemisphere"), new HashSet<>(modes));
        for (String field : CENTIMETER_FIELDS) {
            String path = operand + "." + field;
            Map<String, Object> property = object(fields.get(field), path);
            assertEquals("number", property.get("type"), path);
            assertTrue(CENTIMETERS.matcher(String.valueOf(property.get("description"))).find(),
                    path + " должен описывать величину в сантиметрах");
        }
        Map<String, Object> divisions = object(fields.get("divisions"), operand + ".divisions");
        assertEquals("integer", divisions.get("type"), operand + ".divisions");
        assertFalse(CENTIMETERS.matcher(String.valueOf(divisions.get("description"))).find(),
                "divisions не измеряется в сантиметрах");
    }

    @ParameterizedTest(name = "{0}={1}, batch={2}")
    @MethodSource("oversizedOperands")
    void oversizedOperandIsRejectedBeforeAnySceneChange(String path, double value, boolean inBatch) {
        Map<String, Object> arguments = CentimeterShapeScenario.csgRequest(path);
        String[] parts = path.split("\\.");
        object(arguments.get(parts[0]), parts[0]).put(parts[1], value);

        Map<String, Object> run = run(arguments, inBatch);
        Map<String, Object> result = object(run.get("result"), "Результат команды");
        String message = message(result, inBatch);
        boolean error = inBatch
                ? "error".equals(batchResults(result).get(0).get("status"))
                : Boolean.TRUE.equals(result.get("isError"));

        assertAll(
                () -> assertTrue(error, "Ожидался отказ для " + path + ": " + message),
                () -> assertTrue(Pattern.compile("\\b" + Pattern.quote(path) + "\\b").matcher(message).find(),
                        "Ошибка должна называть полный путь '" + path + "': " + message),
                () -> assertTrue(LIMIT_TOKEN.matcher(message).find(),
                        "Ошибка должна называть предел 100000: " + message),
                () -> assertFalse(message.startsWith("Internal error"), message),
                () -> assertEquals(0, run.get("furnitureCount"), "Мебель не должна добавляться"),
                () -> assertEquals(Collections.emptyList(), run.get("changes"),
                        "До отказа не должно быть даже временных изменений сцены"),
                () -> assertEquals("", ModelDump.diff((String) run.get("before"), (String) run.get("after"))));
    }

    @ParameterizedTest(name = "Рабочий CSG: {0}, batch={1}")
    @MethodSource("validOperands")
    void operandWithinLimitCreatesFurniture(String path, boolean inBatch) {
        Map<String, Object> run = run(CentimeterShapeScenario.csgRequest(path), inBatch);
        Map<String, Object> result = object(run.get("result"), "Результат команды");

        assertEquals(Boolean.FALSE, result.get("isError"), text(result));
        if (inBatch) {
            List<Map<String, Object>> entries = batchResults(result);
            assertEquals(1, entries.size());
            assertEquals("ok", entries.get(0).get("status"), entries.get(0).toString());
            assertEquals(0, ((Number) data(result).get("failed")).intValue());
            assertEquals(1, ((Number) data(result).get("succeeded")).intValue());
        }
        assertEquals(1, run.get("furnitureCount"), "CSG должен добавить один предмет мебели");
    }

    private static String message(Map<String, Object> result, boolean inBatch) {
        if (!inBatch) {
            return text(result);
        }
        assertEquals(Boolean.FALSE, result.get("isError"), text(result));
        List<Map<String, Object>> entries = batchResults(result);
        assertEquals(1, entries.size());
        Map<String, Object> entry = entries.get(0);
        return String.valueOf(entry.get("error".equals(entry.get("status")) ? "message" : "data"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> run(Map<String, Object> arguments, boolean inBatch) {
        return (Map<String, Object>) FullSh3dRuntime.call(
                CentimeterShapeScenario.class.getName(), "run", arguments, inBatch);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Object value, String description) {
        assertInstanceOf(Map.class, value, description);
        return (Map<String, Object>) value;
    }
}
