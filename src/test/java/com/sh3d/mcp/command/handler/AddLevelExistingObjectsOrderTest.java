package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Elevatable;
import com.eteks.sweethome3d.model.HomeObject;
import com.eteks.sweethome3d.model.Level;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code add_level} в доме, где есть объекты, но нет уровней,
 * переносит прежние объекты на уровень в том же порядке, что и Sweet Home 3D.
 *
 * <p>Эталон — SH3D 7.5, {@code PlanController.addLevel(boolean)} (байткод): для дома без уровней сначала
 * {@code createLevel(...)} — {@code new Level(...)} и {@code home.addLevel(level)}, — затем
 * {@code moveHomeItemsToLevel(level)} — {@code setLevel} мебели, стен, комнат, полилиний, размерных линий,
 * надписей. То есть в момент, когда объект получает уровень, уровень уже в доме. Итог одинаков при любом
 * порядке; различие видят слушатели модели (так сцену видят план и 3D-вид SH3D): при обратном порядке объект
 * ссылается на уровень, которого в {@code home.getLevels()} ещё нет.
 *
 * <p>Запрошенный уровень с отметкой 0 сам становится уровнем прежних объектов;
 * если отметка не 0, сначала создаётся нижний уровень, как в SH3D.
 */
class AddLevelExistingObjectsOrderTest {

    @ParameterizedTest(name = "elevation = {0}")
    @ValueSource(doubles = {0.0, 300.0})
    void existingObjectsAreMovedToALevelThatIsAlreadyInTheHome(double elevation) {
        EverythingScene scene = new EverythingScene();
        assertTrue(scene.home.getLevels().isEmpty(), "fixture: a home without levels");
        List<String> notYetInHome = new ArrayList<>();
        List<String> moved = new ArrayList<>();
        for (HomeObject item : items(scene)) {
            item.addPropertyChangeListener(event -> {
                if ("LEVEL".equals(event.getPropertyName())) {
                    String name = item.getClass().getSimpleName();
                    moved.add(name);
                    if (!scene.home.getLevels().contains((Level) event.getNewValue())) {
                        notYetInHome.add(name);
                    }
                }
            });
        }

        Response response = new AddLevelHandler().execute(new Request("add_level",
                params("name", "Requested", "elevation", elevation)), scene.accessor);

        assertTrue(response.isOk(), response.getMessage());
        assertEquals(items(scene).size(), moved.size(), "every existing object gets a level: " + moved);
        assertEquals(new ArrayList<String>(), notYetInHome, "as in SH3D (createLevel, then moveHomeItemsToLevel), "
                + "an object must get its level only after the level was added to the home");
        for (HomeObject item : items(scene)) {
            assertTrue(scene.home.getLevels().contains(levelOf(item)), "fixture: " + item + " ends on a home level");
        }
    }

    private static List<HomeObject> items(EverythingScene scene) {
        return Arrays.asList(scene.wall, scene.otherWall, scene.room, scene.table, scene.door,
                scene.dimensionLine, scene.label, scene.polyline);
    }

    private static Level levelOf(HomeObject item) {
        if (item instanceof Elevatable) {
            return ((Elevatable) item).getLevel();
        }
        throw new AssertionError("not on a level: " + item);
    }

    private static Map<String, Object> params(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
