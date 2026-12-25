package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Home;
import com.sh3d.mcp.bridge.HomeAccessor;

import java.util.List;
import java.util.Map;

import static com.sh3d.mcp.command.handler.InputContractTestSupport.*;

/** Сценарий генерации фигуры в загрузчике с полной средой Java 3D. */
final class CentimeterShapeScenario {
    private CentimeterShapeScenario() {
    }

    /** Радиус проверяется у сферы, размеры и смещения — у параллелепипеда. */
    static Map<String, Object> csgRequest(String path) {
        Map<String, Object> operandA = csgBox();
        Map<String, Object> operandB = csgBox();
        if ("operandA.radius".equals(path)) {
            operandA.put("mode", "sphere");
        } else if ("operandB.radius".equals(path)) {
            operandB.put("mode", "sphere");
        }
        return map("mode", "csg", "operation", "union", "operandA", operandA, "operandB", operandB);
    }

    private static Map<String, Object> csgBox() {
        return map("mode", "box", "width", 10, "depth", 10, "height", 10, "radius", 5,
                "offsetX", 0, "offsetY", 0, "offsetZ", 0, "divisions", 8);
    }

    static Map<String, Object> run(Map<String, Object> arguments, boolean inBatch) {
        Home home = new Home();
        McpClient client = new McpClient(new HomeAccessor(home, Sh3dPreferences.create()));
        String before = ModelDump.of(home);
        List<String> changes = recordChanges(home);
        Map<String, Object> result = inBatch
                ? client.call("batch_commands", map("commands", list(
                        map("action", "generate_shape", "params", arguments))))
                : client.call("generate_shape", arguments);
        return map("result", result, "before", before, "after", ModelDump.of(home), "changes", changes,
                "furnitureCount", home.getFurniture().size());
    }
}
