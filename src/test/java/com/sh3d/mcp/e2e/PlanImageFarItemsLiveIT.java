package com.sh3d.mcp.e2e;

import com.eteks.sweethome3d.io.HomeFileRecorder;
import com.eteks.sweethome3d.model.DimensionLine;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.RecorderException;
import com.eteks.sweethome3d.model.Wall;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * {@code export_plan_image} в приложении на сцене с объектом далеко от остального плана: команда либо
 * сохраняет PNG самого плана, либо отказывает понятным текстом и не меняет сцену. Ответ
 * {@code Plan image export failed: Command failed: -2} — при размерной линии
 * с концом за 1e17 см — недопустим.
 * <p>
 * Далёкий объект ставится командами, которые его принимают, или приходит из файла через {@code load_home}.
 * Изображение шириной 1800 пикселей сохраняется в файл.
 */
class PlanImageFarItemsLiveIT extends LiveTestBase {

    private static final int WIDTH = 1800;

    /** Как далёкий объект попадает в сцену: команда с аргументами или файл, загруженный load_home. */
    static Stream<Arguments> farItems() {
        return Stream.of(
                Arguments.of("add_dimension_line to x = 1e17", (Consumer<PlanImageFarItemsLiveIT>) t ->
                        t.mcp.callTool("add_dimension_line", McpLiveClient.args(
                                "xStart", 0, "yStart", 0, "xEnd", 1e17, "yEnd", 0))),
                Arguments.of("add_label at x = 1e17", (Consumer<PlanImageFarItemsLiveIT>) t ->
                        t.mcp.callTool("add_label", McpLiveClient.args("text", "far", "x", 1e17, "y", 300))),
                Arguments.of("create_wall to x = 1e17", (Consumer<PlanImageFarItemsLiveIT>) t ->
                        t.mcp.callTool("create_wall", McpLiveClient.args(
                                "xStart", 0, "yStart", 400, "xEnd", 1e17, "yEnd", 400))),
                Arguments.of("add_label with fontSize 1e17", (Consumer<PlanImageFarItemsLiveIT>) t ->
                        t.mcp.callTool("add_label", McpLiveClient.args(
                                "text", "huge", "x", 300, "y", 300, "fontSize", 1e17))),
                Arguments.of("load_home of a file with a dimension line ending at Infinity",
                        (Consumer<PlanImageFarItemsLiveIT>) PlanImageFarItemsLiveIT::loadRoomWithInfiniteLine));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("farItems")
    void farItemGivesPlanPngOrClearRefusalAndLeavesSceneUnchanged(String how,
            Consumer<PlanImageFarItemsLiveIT> addFarItem) throws IOException {
        buildRoom();
        addFarItem.accept(this);
        Map<String, Object> before = state();

        Path file = workDir.resolve("plan.png");
        ToolResult result = mcp.callTool("export_plan_image", McpLiveClient.args(
                "width", WIDTH, "filePath", file.toString()));

        if (result.isError()) {
            assertClearRefusal(result.text());
        } else {
            assertPlanPng(file);
        }
        assertEquals(before, state(), "export_plan_image changed the scene");
    }

    /**
     * Дуговая стена 180° до x = 1e18 ({@code create_wall}, затем {@code modify_wall arcExtent}): SH3D сам строит
     * её контур ({@code Wall.getUnjoinedShapePoints}) и заводит список по числу отрезков дуги — при такой длине
     * оно переполняет int. На этой сцене на базе 1.2.0 падают и {@code get_state}, и {@code clear_scene}
     * (слушатели плана SH3D), поэтому сцена сравнивается по файлам {@code save_home}, а в конце стена
     * выпрямляется — иначе следующий тест не очистит сцену.
     */
    @Test
    void farArcWallGivesPlanPngOrClearRefusalAndLeavesSceneUnchanged() throws IOException {
        buildRoom();
        ToolResult created = mcp.callTool("create_wall", McpLiveClient.args(
                "xStart", 0, "yStart", 0, "xEnd", 1e18, "yEnd", 0, "thickness", 20));
        Object id = created.isError() ? null : created.json().get("id");
        try {
            if (id != null) {
                mcp.callTool("modify_wall", McpLiveClient.args("id", id, "arcExtent", 180));
            }
            String before = describe(saveAndReadHome("before"));

            Path file = workDir.resolve("plan.png");
            ToolResult result = mcp.callTool("export_plan_image", McpLiveClient.args(
                    "width", WIDTH, "filePath", file.toString()));

            if (result.isError()) {
                assertClearRefusal(result.text());
            } else {
                assertPlanPng(file);
            }
            assertEquals(before, describe(saveAndReadHome("after")), "export_plan_image changed the scene");
        } finally {
            if (id != null) {
                mcp.callTool("modify_wall", McpLiveClient.args("id", id, "arcExtent", null));
            }
        }
    }

    /** Контроль: та же комната без далёкого объекта сохраняется в PNG. */
    @Test
    void roomWithoutFarItemsIsExported() throws IOException {
        buildRoom();
        Path file = workDir.resolve("plan.png");
        ToolResult result = mcp.callTool("export_plan_image", McpLiveClient.args(
                "width", WIDTH, "filePath", file.toString()));

        assertFalse(result.isError(), "export_plan_image failed: " + result);
        assertPlanPng(file);
    }

    // === Сцены ===

    /** Комната 600×400 со стенами 20 см, размерной линией и надписью. */
    private void buildRoom() {
        mcp.call("create_walls", "x", 0, "y", 0, "width", 600, "height", 400, "thickness", 20);
        mcp.call("add_dimension_line", "xStart", 0, "yStart", 0, "xEnd", 600, "yEnd", 0, "offset", 40);
        mcp.call("add_label", "text", "Kitchen", "x", 300, "y", 200);
    }

    /**
     * Та же комната и размерная линия до x = Infinity — результат сохранения в SH3D
     * (1e40 из запроса во float). Файл пишется с записью Home.xml, которую читает load_home.
     */
    private void loadRoomWithInfiniteLine() {
        // На Java 8 под Xvfb (Temurin 8u, как в CI) Sweet Home 3D сам зависает в отрисовке плана: пунктир
        // размерной линии до бесконечности (PlanComponent.paintDimensionLines, рендерер Pisces) не кончается,
        // и до export_plan_image дело не доходит. С Java 1.8.0_202 из сборки Sweet Home 3D в обычной
        // графической сессии это не воспроизводится — ни через load_home, ни при открытии файла в самом
        // Sweet Home 3D. На Java 9+ случай проверяется.
        assumeFalse("1.8".equals(System.getProperty("sh3d.e2e.appJavaVersion")),
                "Sweet Home 3D on Java 8 under Xvfb hangs painting a dimension line that ends at Infinity");
        Home fixture = new Home();
        fixture.addWall(new Wall(0, 0, 600, 0, 20, 250));
        fixture.addWall(new Wall(600, 0, 600, 400, 20, 250));
        fixture.addWall(new Wall(600, 400, 0, 400, 20, 250));
        fixture.addWall(new Wall(0, 400, 0, 0, 20, 250));
        fixture.addDimensionLine(new DimensionLine(0, 0, 600, 0, 40));
        fixture.addLabel(new Label("Kitchen", 300, 200));
        fixture.addDimensionLine(new DimensionLine(0, 0, Float.POSITIVE_INFINITY, 0, 25));
        String file = workDir.resolve("infinite-line.sh3d").toString();
        try {
            new HomeFileRecorder(0, false, null, false, true).writeHome(fixture, file);
        } catch (RecorderException e) {
            throw new AssertionError("Cannot write the fixture " + file + ": " + e, e);
        }
        mcp.call("clear_scene");
        mcp.call("load_home", "filePath", file);
    }

    // === Проверки ===

    /** Стены, размерные линии и надписи сохранённой сцены с координатами — для сравнения до и после. */
    private static String describe(Home home) {
        StringBuilder sb = new StringBuilder();
        for (Wall wall : home.getWalls()) {
            sb.append("wall ").append(wall.getId()).append(' ').append(wall.getXStart()).append(',')
                    .append(wall.getYStart()).append(" -> ").append(wall.getXEnd()).append(',').append(wall.getYEnd())
                    .append(" t").append(wall.getThickness()).append(" arc ").append(wall.getArcExtent()).append('\n');
        }
        for (DimensionLine line : home.getDimensionLines()) {
            sb.append("dimension ").append(line.getId()).append(' ').append(line.getXStart()).append(',')
                    .append(line.getYStart()).append(" -> ").append(line.getXEnd()).append(',').append(line.getYEnd())
                    .append(" o").append(line.getOffset()).append('\n');
        }
        for (Label label : home.getLabels()) {
            sb.append("label ").append(label.getId()).append(' ').append(label.getText()).append(' ')
                    .append(label.getX()).append(',').append(label.getY()).append('\n');
        }
        return sb.toString();
    }

    /**
     * Отказ понятен, если говорит о сцене, а не пересказывает исключение изнутри SH3D или Java:
     * без обёртки выполнения в EDT, без имени класса исключения и без голого числа в конце.
     */
    private static void assertClearRefusal(String message) {
        assertAll("refusal must explain the problem, got: " + message,
                () -> assertFalse(message.contains("Command failed"), "internal EDT wrapper text"),
                () -> assertFalse(message.contains("EDT"), "internal EDT wrapper text"),
                () -> assertFalse(message.contains("Exception"), "exception class name"),
                () -> assertFalse(message.contains("heap space"), "out-of-memory text"),
                () -> assertFalse(message.matches("(?s).*:\\s*-?\\d+\\s*"), "bare number at the end"),
                () -> assertFalse(message.contains("cannot be <= 0") || message.contains("Dimensions ("),
                        "raw text of java.awt.image"));
    }

    /** PNG нужной ширины, на котором что-то нарисовано: одноцветный лист — не план. */
    private static void assertPlanPng(Path file) throws IOException {
        assertTrue(Files.isRegularFile(file), "the PNG file does not exist: " + file);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(Files.readAllBytes(file)));
        assertNotNull(image, "the PNG file cannot be decoded: " + file);
        assertEquals(WIDTH, image.getWidth(), "requested width");
        assertTrue(hasMoreThanOneColour(image), "the image is a single flat colour "
                + image.getWidth() + "x" + image.getHeight() + ": the plan is not visible on it");
    }

    private static boolean hasMoreThanOneColour(BufferedImage image) {
        int first = image.getRGB(0, 0);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                if (image.getRGB(x, y) != first) {
                    return true;
                }
            }
        }
        return false;
    }
}
