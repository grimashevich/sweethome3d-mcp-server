package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.DimensionLine;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.HomeObject;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.Level;
import com.eteks.sweethome3d.model.Selectable;
import com.eteks.sweethome3d.model.TextStyle;
import com.eteks.sweethome3d.model.UserPreferences;
import com.eteks.sweethome3d.model.Wall;
import com.eteks.sweethome3d.swing.PlanComponent;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code export_plan_image} на сцене с объектом далеко от остального плана: команда либо отдаёт PNG самого
 * плана, либо отказывает понятным текстом и не меняет сцену. Ответ {@code Plan image export failed: Command
 * failed: -2} (размерная линия с концом за 1e17 см) недопустим: из него не понять ни
 * причину, ни что исправить.
 *
 * <p>Отрисовка — настоящим {@link PlanComponent} SH3D 7.5, тем же, что у плагина в приложении:
 * сбой воспроизводится без запущенного приложения. Далёкие объекты — те, что команды 1.2.0 принимают
 * (конечные числа), и те, что приходят из файла ({@code load_home} не проверяет числа сцены).
 *
 * <p>Требования — из описания команды («Exports the current 2D floor plan as a PNG image … showing walls,
 * rooms, furniture outlines, labels, and dimension lines») и CHANGELOG 1.2.0 («export_plan_image restores
 * the selected level and selection»).
 */
class ExportPlanImageFarItemsTest {

    /** Ширина экспортируемого изображения в пикселях. */
    private static final int WIDTH = 1800;

    private static UserPreferences preferences;

    @BeforeAll
    static void loadPreferences() {
        preferences = Sh3dPreferences.create();
    }

    /** Далёкий объект, который команды 1.2.0 принимают или который приходит из файла. */
    static Stream<Arguments> farItems() {
        return Stream.of(
                Arguments.of("dimension line ending at x = 1e17 (add_dimension_line accepts it)",
                        (Consumer<Home>) home -> home.addDimensionLine(new DimensionLine(0, 0, 1e17f, 0, 25))),
                Arguments.of("label at x = 1e17 (add_label accepts it)",
                        (Consumer<Home>) home -> home.addLabel(new Label("far", 1e17f, 300))),
                Arguments.of("wall ending at x = 1e17 (create_wall accepts it)",
                        (Consumer<Home>) home -> home.addWall(new Wall(0, 400, 1e17f, 400, 20, 250))),
                // SH3D сам строит контур дуговой стены (Wall.getUnjoinedShapePoints) и заводит список по числу
                // отрезков дуги — при длине 1e18 оно переполняет int ещё до отрисовки картинки
                Arguments.of("arc wall of 180 degrees ending at x = 1e18 (create_wall, then modify_wall arcExtent)",
                        (Consumer<Home>) home -> {
                            Wall wall = new Wall(0, 0, 1e18f, 0, 20, 250);
                            wall.setArcExtent((float) Math.PI);
                            home.addWall(wall);
                        }),
                Arguments.of("label with font size 1e17 (add_label accepts it)",
                        (Consumer<Home>) home -> {
                            Label label = new Label("huge", 300, 300);
                            label.setStyle(new TextStyle(1e17f));
                            home.addLabel(label);
                        }),
                Arguments.of("dimension line ending at x = Infinity (file saved before 1.2.0, as on the stand)",
                        (Consumer<Home>) home -> home.addDimensionLine(
                                new DimensionLine(0, 0, Float.POSITIVE_INFINITY, 0, 25))),
                Arguments.of("dimension line ending at x = NaN (damaged file)",
                        (Consumer<Home>) home -> home.addDimensionLine(new DimensionLine(0, 0, Float.NaN, 0, 25))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("farItems")
    void farItemGivesPlanPngOrClearRefusalAndLeavesSceneUnchanged(String what, Consumer<Home> addFarItem)
            throws Exception {
        Home home = room();
        addFarItem.accept(home);
        Wall selected = home.getWalls().iterator().next();
        home.setSelectedItems(Collections.singletonList(selected));
        Snapshot before = new Snapshot(home);

        Response response = exportPlan(home, WIDTH);

        if (response.isOk()) {
            assertPlanPng(response, WIDTH);
        } else {
            assertClearRefusal(response.getMessage());
        }
        assertEquals(before, new Snapshot(home), "export_plan_image changed the scene");
        assertEquals(Collections.singletonList(selected), home.getSelectedItems(),
                "export_plan_image must restore the selection");
    }

    /** Контроль: та же комната без далёкого объекта выгружается — тест сам по себе не мешает отрисовке. */
    @Test
    void roomWithoutFarItemsIsExported() throws Exception {
        Response response = exportPlan(room(), WIDTH);

        assertTrue(response.isOk(), "export_plan_image failed: " + response.getMessage());
        assertPlanPng(response, WIDTH);
    }

    /**
     * Сцена во весь диапазон координат, который принимают диалоги самого SH3D (поля X и Y — от
     * {@code -LengthUnit.getMaximumLength()} до {@code +getMaximumLength()}, у сантиметров 100 000 см),
     * выгружается: защита от далёких объектов не должна отказывать планам, которые SH3D строит сам.
     */
    @Test
    void planSpanningSweetHome3dCoordinateRangeIsExported() throws Exception {
        float max = preferences.getLengthUnit().getMaximumLength();
        Home home = room();
        home.addWall(new Wall(-max, -max, max, -max, 20, 250));
        home.addWall(new Wall(max, -max, max, max, 20, 250));
        home.addWall(new Wall(max, max, -max, max, 20, 250));
        home.addWall(new Wall(-max, max, -max, -max, 20, 250));

        Response response = exportPlan(home, WIDTH);

        assertTrue(response.isOk(), "export_plan_image failed: " + response.getMessage());
        assertPlanPng(response, WIDTH);
    }

    // === Предел 1 000 000 см (10 км) на рамку всего плана ===
    //
    // Рамка — по всем объектам, которые уходят в картинку (home.getSelectableViewableItems()); отказ называет
    // размеры этой рамки и id объекта, дальше всех отстоящего от начала координат.

    /**
     * Короткая стена за 1 000 000 см от комнаты у начала координат: в отказе — размеры плана из комнаты и
     * стены вместе (ширина не меньше удаления стены, высота не меньше высоты комнаты) и id стены.
     */
    @Test
    void shortFarWallBesideRoomIsRefusedWithSizeOfWholePlanAndWallId() throws Exception {
        Home home = room();
        Wall far = new Wall(1_000_001, 0, 1_000_101, 0, 20, 250);
        home.addWall(far);
        Snapshot before = new Snapshot(home);

        Response response = exportPlan(home, WIDTH);

        assertFalse(response.isOk(), "a plan wider than 1 000 000 cm must be refused, got an image");
        String message = response.getMessage();
        assertClearRefusal(message);
        assertTooLarge(message);
        double[] span = planSpan(message);
        assertTrue(span[0] >= 1_000_000,
                "the stated width must cover the room and the far wall (>= 1 000 000 cm): " + message);
        assertTrue(span[1] >= 400, "the stated height must cover the 400 cm room: " + message);
        assertTrue(message.contains(far.getId()), "the far wall " + far.getId() + " must be named: " + message);
        assertEquals(before, new Snapshot(home), "export_plan_image changed the scene");
    }

    /**
     * Стена у x = 2 000 000 и размерная линия до x = 1e17: назван самый далёкий от начала координат объект —
     * линия, а не стена.
     */
    @Test
    void refusalNamesItemFarthestFromOrigin() throws Exception {
        Home home = room();
        Wall wall = new Wall(2_000_000, 0, 2_000_100, 0, 20, 250);
        DimensionLine line = new DimensionLine(0, 0, 1e17f, 0, 25);
        home.addWall(wall);
        home.addDimensionLine(line);

        Response response = exportPlan(home, WIDTH);

        assertFalse(response.isOk(), "a plan 1e17 cm wide must be refused, got an image");
        String message = response.getMessage();
        assertClearRefusal(message);
        assertTooLarge(message);
        assertTrue(message.contains(line.getId()),
                "the farthest item is the dimension line " + line.getId() + ": " + message);
        assertFalse(message.contains(wall.getId()),
                "the nearer wall " + wall.getId() + " must not be named as the farthest item: " + message);
    }

    /**
     * Комната 620×420 у x = 1 000 001 без компаса (он стоит у начала координат и растянул бы рамку):
     * план мал, значит выгружается, а сцена, выделение и выбранный уровень остаются прежними.
     */
    @Test
    void smallPlanFarFromOriginWithHiddenCompassIsExported() throws Exception {
        Home home = new Home();
        Level ground = new Level("Ground", 0, 12, 250);
        home.addLevel(ground);
        home.addLevel(new Level("Upper", 250, 12, 250));
        home.setSelectedLevel(ground);
        addRoom(home, 1_000_001);
        home.getCompass().setVisible(false);
        Wall selected = home.getWalls().iterator().next();
        home.setSelectedItems(Collections.singletonList(selected));
        Snapshot before = new Snapshot(home);

        Response response = exportPlan(home, WIDTH);

        assertTrue(response.isOk(), "a 620 x 420 cm plan must be exported wherever it lies, got: "
                + response.getMessage());
        assertPlanPng(response, WIDTH);
        assertEquals(before, new Snapshot(home), "export_plan_image changed the scene");
        assertEquals(Collections.singletonList(selected), home.getSelectedItems(),
                "export_plan_image must restore the selection");
        assertSame(ground, home.getSelectedLevel(), "export_plan_image must restore the selected level");
    }

    @ParameterizedTest(name = "height axis: {0}")
    @ValueSource(booleans = {false, true})
    void planFrameOfExactlyLimitIsExported(boolean vertical) throws Exception {
        Home home = frameScene(vertical, 0);
        assertEquals(1_000_000, extent(home, vertical), 0, "test scene: the frame must be exactly 1 000 000 cm");

        Response response = exportPlan(home, WIDTH);

        assertTrue(response.isOk(), "a plan of exactly 1 000 000 cm must be exported, got: "
                + response.getMessage());
        assertPlanPng(response, WIDTH);
    }

    /** Все значения объектов — не больше 1 000 000 по модулю, но рамка на 1 см больше предела. */
    @ParameterizedTest(name = "height axis: {0}")
    @ValueSource(booleans = {false, true})
    void planFrameOneCentimetreOverLimitIsRefused(boolean vertical) throws Exception {
        Home home = frameScene(vertical, -1);
        assertEquals(1_000_001, extent(home, vertical), 0, "test scene: the frame must be 1 000 001 cm");
        Snapshot before = new Snapshot(home);

        Response response = exportPlan(home, WIDTH);

        assertFalse(response.isOk(), "a plan of 1 000 001 cm must be refused, got an image");
        assertClearRefusal(response.getMessage());
        assertTooLarge(response.getMessage());
        assertEquals(before, new Snapshot(home), "export_plan_image changed the scene");
    }

    /** Не конечное значение объекта — отказ, по которому объект можно найти и удалить: с его id. */
    static Stream<Arguments> nonFiniteItems() {
        return Stream.of(
                Arguments.of("wall with xEnd = NaN (damaged file)",
                        (Function<Home, HomeObject>) home -> {
                            Wall wall = new Wall(0, 400, Float.NaN, 400, 20, 250);
                            home.addWall(wall);
                            return wall;
                        }),
                Arguments.of("label with font size Infinity (damaged file)",
                        (Function<Home, HomeObject>) home -> {
                            Label label = new Label("huge", 300, 300);
                            label.setStyle(new TextStyle(Float.POSITIVE_INFINITY));
                            home.addLabel(label);
                            return label;
                        }));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonFiniteItems")
    void nonFiniteItemIsRefusedWithItsId(String what, Function<Home, HomeObject> addNonFinite) throws Exception {
        Home home = room();
        HomeObject item = addNonFinite.apply(home);
        Snapshot before = new Snapshot(home);

        Response response = exportPlan(home, WIDTH);

        assertFalse(response.isOk(), what + " must be refused, got an image");
        assertClearRefusal(response.getMessage());
        assertTrue(response.getMessage().contains(item.getId()),
                "the refusal must name " + item.getId() + ": " + response.getMessage());
        assertEquals(before, new Snapshot(home), "export_plan_image changed the scene");
    }

    // === Помощники ===

    /** Комната 600×400 без уровней, со стенами 20 см, размерной линией и надписью. */
    private static Home room() {
        Home home = new Home();
        home.addWall(new Wall(0, 0, 600, 0, 20, 250));
        home.addWall(new Wall(600, 0, 600, 400, 20, 250));
        home.addWall(new Wall(600, 400, 0, 400, 20, 250));
        home.addWall(new Wall(0, 400, 0, 0, 20, 250));
        home.addDimensionLine(new DimensionLine(0, 0, 600, 0, 40));
        home.addLabel(new Label("Kitchen", 300, 200));
        return home;
    }

    /** Комната 600×400 со стенами 20 см, размерной линией и надписью, левый верхний угол — в (x, 0). */
    private static void addRoom(Home home, float x) {
        home.addWall(new Wall(x, 0, x + 600, 0, 20, 250));
        home.addWall(new Wall(x + 600, 0, x + 600, 400, 20, 250));
        home.addWall(new Wall(x + 600, 400, x, 400, 20, 250));
        home.addWall(new Wall(x, 400, x, 0, 20, 250));
        home.addDimensionLine(new DimensionLine(x, 0, x + 600, 0, 40));
        home.addLabel(new Label("Kitchen", x + 300, 200));
    }

    /**
     * Две параллельные длинные стены от {@code start} до 1 000 000 вдоль оси X (или Y при {@code vertical}),
     * в 500 000 см друг от друга, компас скрыт: размер рамки плана вдоль оси — {@code 1 000 000 − start}.
     */
    private static Home frameScene(boolean vertical, float start) {
        Home home = new Home();
        if (vertical) {
            home.addWall(new Wall(0, start, 0, 1_000_000, 20, 250));
            home.addWall(new Wall(500_000, start, 500_000, 1_000_000, 20, 250));
        } else {
            home.addWall(new Wall(start, 0, 1_000_000, 0, 20, 250));
            home.addWall(new Wall(start, 500_000, 1_000_000, 500_000, 20, 250));
        }
        home.getCompass().setVisible(false);
        return home;
    }

    /** Размер рамки точек всех объектов плана вдоль оси X (или Y). */
    private static double extent(Home home, boolean vertical) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (Selectable item : home.getSelectableViewableItems()) {
            for (float[] point : item.getPoints()) {
                float value = point[vertical ? 1 : 0];
                min = Math.min(min, value);
                max = Math.max(max, value);
            }
        }
        return max - min;
    }

    private static void assertTooLarge(String message) {
        assertTrue(message.toLowerCase().contains("too large"), "the refusal must say the plan is too large: "
                + message);
    }

    /** Ширина и высота плана из текста отказа: первая пара «ширина x высота». */
    private static double[] planSpan(String message) {
        String number = "(\\d[\\d,]*(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)";
        Matcher matcher = Pattern.compile(number + "\\s*(?:x|×|by)\\s*" + number).matcher(message);
        assertTrue(matcher.find(), "the refusal must state the plan size as \"<width> x <height>\": " + message);
        return new double[] {Double.parseDouble(matcher.group(1).replace(",", "")),
                Double.parseDouble(matcher.group(2).replace(",", ""))};
    }

    /** Выгрузка плана так, как её делает плагин в приложении: компонент плана SH3D создаётся в EDT. */
    private static Response exportPlan(Home home, int width) throws Exception {
        AtomicReference<PlanComponent> plan = new AtomicReference<>();
        SwingUtilities.invokeAndWait(() -> plan.set(new PlanComponent(home, preferences, null)));
        ExportPlanImageHandler handler = new ExportPlanImageHandler(plan.get());
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("width", (double) width);
        return handler.execute(new Request("export_plan_image", params), new HomeAccessor(home, preferences));
    }

    /** PNG нужной ширины, на котором что-то нарисовано: одноцветный лист — не план. */
    private static void assertPlanPng(Response response, int width) throws IOException {
        Object base64 = response.getData().get("_image");
        assertTrue(base64 instanceof String, "no inline image in the response: " + response.getData().keySet());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode((String) base64)));
        assertNotNull(image, "the returned image is not a readable PNG");
        assertEquals(width, image.getWidth(), "requested width");
        assertTrue(image.getHeight() > 0, "image height");
        assertTrue(hasMoreThanOneColour(image),
                "the image is a single flat colour " + image.getWidth() + "x" + image.getHeight()
                        + ": the plan is not visible on it");
    }

    /**
     * Отказ понятен, если говорит о сцене, а не пересказывает исключение изнутри SH3D или Java:
     * без обёртки выполнения в EDT, без имени класса исключения и без голого числа в конце.
     */
    private static void assertClearRefusal(String message) {
        assertNotNull(message, "error without a message");
        assertAll("refusal must explain the problem, got: " + message,
                () -> assertFalse(message.contains("Command failed"), "internal EDT wrapper text"),
                () -> assertFalse(message.contains("EDT"), "internal EDT wrapper text"),
                () -> assertFalse(message.contains("Exception"), "exception class name"),
                () -> assertFalse(message.contains("heap space"), "out-of-memory text"),
                () -> assertFalse(message.matches("(?s).*:\\s*-?\\d+\\s*"), "bare number at the end"),
                () -> assertFalse(message.contains("cannot be <= 0") || message.contains("Dimensions ("),
                        "raw text of java.awt.image"));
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

    /** Объекты сцены и их координаты: сравнение до и после выгрузки. */
    private static final class Snapshot {
        private final List<String> items = new ArrayList<>();

        Snapshot(Home home) {
            for (Wall wall : home.getWalls()) {
                items.add("wall " + wall.getId() + " " + wall.getXStart() + "," + wall.getYStart() + " -> "
                        + wall.getXEnd() + "," + wall.getYEnd() + " t" + wall.getThickness()
                        + " arc " + wall.getArcExtent());
            }
            for (DimensionLine line : home.getDimensionLines()) {
                items.add("dimension " + line.getId() + " " + line.getXStart() + "," + line.getYStart() + " -> "
                        + line.getXEnd() + "," + line.getYEnd() + " o" + line.getOffset());
            }
            for (Label label : home.getLabels()) {
                items.add("label " + label.getId() + " " + label.getText() + " " + label.getX() + "," + label.getY()
                        + " " + (label.getStyle() != null ? label.getStyle().getFontSize() : null));
            }
            items.add("furniture " + home.getFurniture().size() + ", rooms " + home.getRooms().size()
                    + ", polylines " + home.getPolylines().size() + ", levels " + home.getLevels().size()
                    + ", selected level " + home.getSelectedLevel());
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Snapshot && items.equals(((Snapshot) o).items);
        }

        @Override
        public int hashCode() {
            return items.hashCode();
        }

        @Override
        public String toString() {
            return String.join("\n", items);
        }
    }
}
