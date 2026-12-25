package com.sh3d.mcp.command.util;

import com.eteks.sweethome3d.model.DimensionLine;
import com.eteks.sweethome3d.model.HomeObject;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.model.Selectable;
import com.eteks.sweethome3d.model.TextStyle;
import com.eteks.sweethome3d.model.Wall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Проверка рамки плана перед выгрузкой картинкой ({@code export_plan_image}), без отрисовки.
 *
 * <p>Требования: план, объекты которого укладываются в 1 000 000 см (10 км) по ширине и по высоте рамки,
 * допускается ({@code null}); больший — отказ, в котором названы размеры всего плана и id объекта, дальше
 * всех отстоящего от начала координат; не конечное значение (координата, размер шрифта подписи) — отказ с id
 * этого объекта. Рамка — по точкам всех переданных объектов ({@code getPoints()}): один далёкий объект не
 * подменяет собой план.
 */
class PlanImageBoundsValidatorTest {

    private static final float LIMIT = 1_000_000f;

    /** Размеры плана в тексте отказа: первая пара «ширина x высота». */
    private static final Pattern SPAN = Pattern.compile(
            "(\\d[\\d,]*(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)\\s*(?:x|×|by)\\s*(\\d[\\d,]*(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)");

    // === Обычный план ===

    @Test
    void ordinaryRoomIsAccepted() {
        assertNull(PlanImageBoundsValidator.validate(roomAt(0)));
    }

    /** Предел — на размер плана, а не на удаление от начала координат: комната 620×420 у x = 1 000 001. */
    @Test
    void smallPlanFarFromOriginIsAccepted() {
        List<Selectable> items = roomAt(1_000_001);

        assertNull(PlanImageBoundsValidator.validate(items),
                "a 620 x 420 cm plan must be accepted wherever it lies");
    }

    // === Размеры всего плана в отказе ===

    /**
     * Короткая стена за 1 000 000 см от комнаты у начала координат: план — комната и стена вместе, его
     * ширина не меньше удаления стены, высота не меньше высоты комнаты.
     */
    @Test
    void shortFarWallBesideRoomIsRefusedWithSizeOfWholePlan() {
        List<Selectable> items = roomAt(0);
        Wall far = new Wall(1_000_001, 0, 1_000_101, 0, 20, 250);
        items.add(far);

        String refusal = PlanImageBoundsValidator.validate(items);

        assertNotNull(refusal, "a plan wider than 1 000 000 cm must be refused");
        assertTooLarge(refusal);
        double[] span = span(refusal);
        assertTrue(span[0] >= 1_000_000,
                "the stated width must cover the room and the far wall (>= 1 000 000 cm): " + refusal);
        assertTrue(span[1] >= 400, "the stated height must cover the 400 cm room: " + refusal);
        assertTrue(refusal.contains(far.getId()), "the far wall " + far.getId() + " must be named: " + refusal);
    }

    /**
     * Назван объект, дальше всех отстоящий от начала координат: размерная линия до x = 1e17, а не стена у
     * x = 2 000 000, хотя и стена за пределом.
     */
    @Test
    void refusalNamesItemFarthestFromOrigin() {
        List<Selectable> items = roomAt(0);
        Wall wall = new Wall(2_000_000, 0, 2_000_100, 0, 20, 250);
        DimensionLine line = new DimensionLine(0, 0, 1e17f, 0, 25);
        items.add(wall);
        items.add(line);

        String refusal = PlanImageBoundsValidator.validate(items);

        assertNotNull(refusal, "a plan 1e17 cm wide must be refused");
        assertTooLarge(refusal);
        assertTrue(refusal.contains(line.getId()),
                "the farthest item is the dimension line " + line.getId() + ": " + refusal);
        assertFalse(refusal.contains(wall.getId()),
                "the nearer wall " + wall.getId() + " must not be named as the farthest item: " + refusal);
    }

    // === Граница 1 000 000 см ===

    @ParameterizedTest(name = "height axis: {0}")
    @ValueSource(booleans = {false, true})
    void planFrameOfExactlyLimitIsAccepted(boolean vertical) {
        List<Selectable> items = frameScene(vertical, 0);
        assertEquals(LIMIT, extent(items, vertical), 0, "test scene: the frame must be exactly 1 000 000 cm");

        assertNull(PlanImageBoundsValidator.validate(items), "a plan of exactly 1 000 000 cm must be accepted");
    }

    /** Все значения объектов — не больше 1 000 000 по модулю, но рамка на 1 см больше предела. */
    @ParameterizedTest(name = "height axis: {0}")
    @ValueSource(booleans = {false, true})
    void planFrameOneCentimetreOverLimitIsRefused(boolean vertical) {
        List<Selectable> items = frameScene(vertical, -1);
        assertEquals(LIMIT + 1, extent(items, vertical), 0, "test scene: the frame must be 1 000 001 cm");

        String refusal = PlanImageBoundsValidator.validate(items);

        assertNotNull(refusal, "a plan of 1 000 001 cm must be refused");
        assertTooLarge(refusal);
        double[] span = span(refusal);
        assertTrue(span[vertical ? 1 : 0] > LIMIT, "the stated size must exceed the limit: " + refusal);
    }

    // === Не конечные значения ===

    static Stream<Arguments> nonFiniteItems() {
        return Stream.of(
                Arguments.of("wall with xEnd = NaN",
                        (Supplier<Selectable>) () -> new Wall(0, 400, Float.NaN, 400, 20, 250)),
                Arguments.of("label with font size Infinity",
                        (Supplier<Selectable>) () -> {
                            Label label = new Label("huge", 300, 300);
                            label.setStyle(new TextStyle(Float.POSITIVE_INFINITY));
                            return label;
                        }),
                Arguments.of("dimension line with xEnd = Infinity",
                        (Supplier<Selectable>) () -> new DimensionLine(0, 0, Float.POSITIVE_INFINITY, 0, 25)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("nonFiniteItems")
    void nonFiniteItemIsRefusedWithItsId(String what, Supplier<Selectable> nonFinite) {
        Selectable item = nonFinite.get();
        List<Selectable> items = roomAt(0);
        items.add(item);

        String refusal = PlanImageBoundsValidator.validate(items);

        assertNotNull(refusal, what + " must be refused");
        String id = ((HomeObject) item).getId();
        assertTrue(refusal.contains(id), "the refusal must name " + id + ": " + refusal);
    }

    // === Помощники ===

    /** Комната 600×400 со стенами 20 см, размерной линией и надписью, левый верхний угол — в (x, 0). */
    private static List<Selectable> roomAt(float x) {
        List<Selectable> items = new ArrayList<>();
        items.add(new Wall(x, 0, x + 600, 0, 20, 250));
        items.add(new Wall(x + 600, 0, x + 600, 400, 20, 250));
        items.add(new Wall(x + 600, 400, x, 400, 20, 250));
        items.add(new Wall(x, 400, x, 0, 20, 250));
        items.add(new DimensionLine(x, 0, x + 600, 0, 40));
        items.add(new Label("Kitchen", x + 300, 200));
        return items;
    }

    /**
     * Две параллельные длинные стены от {@code start} до 1 000 000 вдоль оси X (или Y при {@code vertical}),
     * в 500 000 см друг от друга: размер рамки вдоль оси — {@code 1 000 000 − start}, поперёк — около 500 000.
     */
    static List<Selectable> frameScene(boolean vertical, float start) {
        List<Selectable> items = new ArrayList<>();
        if (vertical) {
            items.add(new Wall(0, start, 0, LIMIT, 20, 250));
            items.add(new Wall(500_000, start, 500_000, LIMIT, 20, 250));
        } else {
            items.add(new Wall(start, 0, LIMIT, 0, 20, 250));
            items.add(new Wall(start, 500_000, LIMIT, 500_000, 20, 250));
        }
        return items;
    }

    /** Размер рамки точек объектов вдоль оси X (или Y). */
    static double extent(List<Selectable> items, boolean vertical) {
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (Selectable item : items) {
            for (float[] point : item.getPoints()) {
                float value = point[vertical ? 1 : 0];
                min = Math.min(min, value);
                max = Math.max(max, value);
            }
        }
        return max - min;
    }

    private static void assertTooLarge(String refusal) {
        assertTrue(refusal.toLowerCase().contains("too large"), "the refusal must say the plan is too large: "
                + refusal);
    }

    private static double[] span(String refusal) {
        Matcher matcher = SPAN.matcher(refusal);
        assertTrue(matcher.find(), "the refusal must state the plan size as \"<width> x <height>\": " + refusal);
        return new double[] {number(matcher.group(1)), number(matcher.group(2))};
    }

    private static double number(String text) {
        return Double.parseDouble(text.replace(",", ""));
    }
}
