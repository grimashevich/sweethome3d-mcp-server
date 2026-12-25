package com.sh3d.mcp.e2e;

import com.eteks.sweethome3d.io.DefaultFurnitureCatalog;
import com.eteks.sweethome3d.model.CatalogDoorOrWindow;
import com.eteks.sweethome3d.model.CatalogPieceOfFurniture;
import com.eteks.sweethome3d.model.FurnitureCategory;
import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.HomeDoorOrWindow;
import com.eteks.sweethome3d.model.HomePieceOfFurniture;
import com.eteks.sweethome3d.model.Wall;

import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Сторона стены у двери и окна: параметр {@code side} команды {@code place_door_or_window} —
 * к какой грани стены обращено лицо изделия, туда открывается дверь. Грани — если смотреть от начала
 * стены к концу (ось Y вниз): левая {@code start + (sinθ, −cosθ)·T/2}, правая
 * {@code start + (−sinθ, cosθ)·T/2}; по умолчанию {@code "right"}.
 * <p>
 * Эталон — Sweet Home 3D 7.5 при перетаскивании двери в стену
 * ({@code PlanController.adjustPieceOfFurnitureOnWallAt}): {@code right} — угол стены, {@code left} — угол
 * стены + π. Нерастягиваемое изделие (модель открытой двери {@code eTeks#openDoor}) сохраняет глубину,
 * лицевая кромка коробки ложится на выбранную грань, утопленная на ε/2 (ε = 0.00075 см). Растягиваемое —
 * как без {@code side}: коробка ровно в толщину стены по центру, меняется только угол.
 * <p>
 * Положение проверяется по сохранённой сцене, прочитанной через API Sweet Home 3D, угол и глубина — ещё и
 * по {@code get_state}.
 */
class DoorSideLiveIT extends LiveTestBase {

    /** Нерастягиваемая модель каталога по умолчанию: глубина 68, коробка [1; 8,5] см от задней грани. */
    private static final String OPEN_DOOR = "eTeks#openDoor";

    /** Запас толщины Sweet Home 3D (thicknessEpsilon в PlanController), см. */
    private static final double SH3D_THICKNESS_EPSILON = 0.00075;

    /** Допуск кромок коробки нерастягиваемого изделия, см. */
    private static final double EDGE_EPS = 1e-3;

    /** Допуск посадки растягиваемого изделия, см: Sweet Home 3D добавляет к глубине доли миллиметра. */
    private static final double FIT_EPS = 0.05;

    @Test
    void openDoorFrameFaceLiesOnTheChosenWallFace() {
        // Пример: стена (0,0)–(400,0) толщиной 20; right — коробка по нормали [2,5; 10],
        // left — [−10; −2,5], без side — как right
        CatalogDoorOrWindow catalog = catalogDoorOrWindow(listedCatalogId(OPEN_DOOR));
        assertFalse(catalog.isResizable() && catalog.isWidthDepthDeformable(),
                OPEN_DOOR + " must be a piece that cannot stretch");
        String wallId = str(mcp.call("create_wall",
                "xStart", 0, "yStart", 0, "xEnd", 400, "yEnd", 0, "thickness", 20, "height", 250), "id");

        String right = str(mcp.call("place_door_or_window",
                "catalogId", OPEN_DOOR, "wallId", wallId, "position", 0.25, "side", "right"), "id");
        String left = str(mcp.call("place_door_or_window",
                "catalogId", OPEN_DOOR, "wallId", wallId, "position", 0.75, "side", "left"), "id");
        String byDefault = str(mcp.call("place_door_or_window",
                "catalogId", OPEN_DOOR, "wallId", wallId, "position", 0.5), "id");

        List<Map<String, Object>> furniture = objects(state(), "furniture");
        assertAll("get_state",
                () -> assertEquals(0.0, num(byId(furniture, right), "angle"), RESPONSE_EPS, "right: angle"),
                () -> assertEquals(180.0, num(byId(furniture, left), "angle"), RESPONSE_EPS, "left: angle"),
                () -> assertEquals(0.0, num(byId(furniture, byDefault), "angle"), RESPONSE_EPS, "default: angle"),
                () -> assertEquals(catalog.getDepth(), num(byId(furniture, right), "depth"), RESPONSE_EPS,
                        "right: depth"),
                () -> assertEquals(catalog.getDepth(), num(byId(furniture, left), "depth"), RESPONSE_EPS,
                        "left: depth"));

        Home home = saveAndReadHome("open-door-sides");
        Wall wall = wallById(home, wallId);
        double face = wall.getThickness() / 2 - SH3D_THICKNESS_EPSILON / 2;
        HomeDoorOrWindow rightDoor = door(home, right);
        HomeDoorOrWindow leftDoor = door(home, left);
        HomeDoorOrWindow defaultDoor = door(home, byDefault);
        double[] r = frameEdges(rightDoor, wall);
        double[] l = frameEdges(leftDoor, wall);
        double[] d = frameEdges(defaultDoor, wall);
        assertAll("saved home",
                () -> assertEquals(face, r[1], EDGE_EPS, "right: frame front edge on the right face"),
                () -> assertEquals(2.5, r[0], EDGE_EPS, "right: frame back edge"),
                () -> assertEquals(-face, l[1], EDGE_EPS, "left: frame front edge on the left face"),
                () -> assertEquals(-2.5, l[0], EDGE_EPS, "left: frame back edge"),
                () -> assertEquals(face, d[1], EDGE_EPS, "default: frame front edge on the right face"),
                () -> assertEquals(0.0, angleGap(rightDoor.getAngle(), 0), 1e-5, "right: angle"),
                () -> assertEquals(0.0, angleGap(leftDoor.getAngle(), Math.PI), 1e-5, "left: angle"),
                () -> assertEquals(catalog.getDepth(), rightDoor.getDepth(), MODEL_EPS, "right: depth unchanged"),
                () -> assertEquals(catalog.getDepth(), leftDoor.getDepth(), MODEL_EPS, "left: depth unchanged"),
                () -> assertEquals(100.0, alongWall(rightDoor, wall), EDGE_EPS, "right: centre along the wall"),
                () -> assertEquals(300.0, alongWall(leftDoor, wall), EDGE_EPS, "left: centre along the wall"),
                () -> assertTrue(rightDoor.isBoundToWall(), "right: bound to the wall"),
                () -> assertTrue(leftDoor.isBoundToWall(), "left: bound to the wall"));
    }

    @Test
    void stretchableDoorOnTheLeftSideTurnsAndKeepsTheFrameCentred() {
        String catalogId = stretchableCatalogId();
        CatalogDoorOrWindow catalog = catalogDoorOrWindow(catalogId);
        String wallId = str(mcp.call("create_wall",
                "xStart", 0, "yStart", 0, "xEnd", 400, "yEnd", 0, "thickness", 20, "height", 250), "id");

        String id = str(mcp.call("place_door_or_window",
                "catalogId", catalogId, "wallId", wallId, "side", "left"), "id");

        Map<String, Object> inState = byId(objects(state(), "furniture"), id);
        assertEquals(180.0, num(inState, "angle"), RESPONSE_EPS, catalogId + ": get_state angle");

        Home home = saveAndReadHome("stretchable-door-left");
        Wall wall = wallById(home, wallId);
        HomeDoorOrWindow door = door(home, id);
        double[] edges = frameEdges(door, wall);
        double half = wall.getThickness() / 2;
        assertAll(catalogId + " on the left side",
                () -> assertEquals(0.0, angleGap(door.getAngle(), Math.PI), 1e-5, "angle"),
                () -> assertEquals(wall.getThickness() / catalog.getWallThickness() + SH3D_THICKNESS_EPSILON,
                        door.getDepth(), MODEL_EPS, "depth stretched as without side"),
                () -> assertEquals(half, edges[0], FIT_EPS, "frame back edge on the right face"),
                () -> assertEquals(-half, edges[1], FIT_EPS, "frame front edge on the left face"),
                () -> assertEquals(0.0, (edges[0] + edges[1]) / 2, FIT_EPS, "frame centred on the wall axis"),
                () -> assertEquals(200.0, alongWall(door, wall), FIT_EPS, "centre along the wall"),
                () -> assertTrue(door.isBoundToWall(), "bound to the wall"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void sideIsDeclaredInTheToolSchema() {
        Map<String, Object> tool = null;
        for (Map<String, Object> candidate : mcp.listTools()) {
            if ("place_door_or_window".equals(candidate.get("name"))) {
                tool = candidate;
            }
        }
        assertNotNull(tool, "tools/list has no place_door_or_window");
        Map<String, Object> properties = (Map<String, Object>) ((Map<String, Object>) tool.get("inputSchema"))
                .get("properties");
        Map<String, Object> side = (Map<String, Object>) properties.get("side");
        assertNotNull(side, "place_door_or_window must declare 'side': " + properties.keySet());
        assertEquals("string", side.get("type"));
        assertEquals(Set.of("right", "left"), new HashSet<>((Collection<?>) side.get("enum")));
        assertEquals("right", side.get("default"));
    }

    @Test
    void unknownSideIsRejectedAndNothingIsPlaced() {
        String wallId = str(mcp.call("create_wall",
                "xStart", 0, "yStart", 0, "xEnd", 400, "yEnd", 0, "thickness", 20), "id");

        ToolResult result = mcp.callTool("place_door_or_window",
                McpLiveClient.args("catalogId", listedCatalogId(OPEN_DOOR), "wallId", wallId, "side", "top"));

        assertTrue(result.isError(), "side 'top' must be rejected: " + result);
        assertTrue(result.text().contains("right") && result.text().contains("left"),
                "the error lists the allowed values: " + result.text());
        assertTrue(objects(state(), "furniture").isEmpty(), "nothing must be placed after the error");
    }

    // === Помощники ===

    /** Идентификатор из ответа {@code list_furniture_catalog}: изделие должно быть в каталоге приложения. */
    private String listedCatalogId(String catalogId) {
        for (Map<String, Object> item : catalogDoorsAndWindows()) {
            if (catalogId.equals(item.get("catalogId"))) {
                return catalogId;
            }
        }
        throw new AssertionError("list_furniture_catalog does not offer " + catalogId);
    }

    /** Первая растягиваемая дверь каталога с коробкой не у задней грани (wallDistance > 0). */
    private String stretchableCatalogId() {
        for (Map<String, Object> item : catalogDoorsAndWindows()) {
            CatalogDoorOrWindow catalog = findCatalogDoorOrWindow(str(item, "catalogId"));
            if (catalog != null && catalog.isResizable() && catalog.isWidthDepthDeformable()
                    && catalog.getWallThickness() > 0 && catalog.getWallDistance() > 0) {
                return catalog.getId();
            }
        }
        throw new AssertionError("the catalog offers no stretchable door with a frame off its back face");
    }

    private List<Map<String, Object>> catalogDoorsAndWindows() {
        List<Map<String, Object>> items =
                objects(mcp.call("list_furniture_catalog", "type", "doorOrWindow"), "furniture");
        assertFalse(items.isEmpty(), "the catalog must offer at least one door or window");
        return items;
    }

    private static CatalogDoorOrWindow catalogDoorOrWindow(String catalogId) {
        CatalogDoorOrWindow catalog = findCatalogDoorOrWindow(catalogId);
        if (catalog == null) {
            throw new AssertionError("The default Sweet Home 3D catalog has no door or window " + catalogId);
        }
        return catalog;
    }

    private static CatalogDoorOrWindow findCatalogDoorOrWindow(String catalogId) {
        for (FurnitureCategory category : new DefaultFurnitureCatalog().getCategories()) {
            for (CatalogPieceOfFurniture piece : category.getFurniture()) {
                if (catalogId.equals(piece.getId()) && piece instanceof CatalogDoorOrWindow) {
                    return (CatalogDoorOrWindow) piece;
                }
            }
        }
        return null;
    }

    private static HomeDoorOrWindow door(Home home, String id) {
        HomePieceOfFurniture piece = pieceById(home, id);
        assertTrue(piece instanceof HomeDoorOrWindow, "saved as " + piece.getClass().getSimpleName());
        return (HomeDoorOrWindow) piece;
    }

    /**
     * Знаковые расстояния от оси стены до задней и лицевой кромок коробки, по нормали к правой грани
     * (−sinθ, cosθ): {задняя, лицевая}. Коробка начинается в доле {@code wallDistance} глубины от задней
     * грани изделия и занимает долю {@code wallThickness}; лицо изделия при угле a смотрит в (−sin a, cos a).
     */
    private static double[] frameEdges(HomeDoorOrWindow piece, Wall wall) {
        double a = Math.atan2(wall.getYEnd() - wall.getYStart(), wall.getXEnd() - wall.getXStart());
        double nx = -Math.sin(a);
        double ny = Math.cos(a);
        double fx = -Math.sin(piece.getAngle());
        double fy = Math.cos(piece.getAngle());
        double depth = piece.getDepth();
        double backX = piece.getX() - fx * depth / 2;
        double backY = piece.getY() - fy * depth / 2;
        double start = piece.getWallDistance() * depth;
        double end = (piece.getWallDistance() + piece.getWallThickness()) * depth;
        double back = (backX + fx * start - wall.getXStart()) * nx + (backY + fy * start - wall.getYStart()) * ny;
        double front = (backX + fx * end - wall.getXStart()) * nx + (backY + fy * end - wall.getYStart()) * ny;
        return new double[] {back, front};
    }

    /** Расстояние от начала стены до центра изделия вдоль стены, см. */
    private static double alongWall(HomePieceOfFurniture piece, Wall wall) {
        double dx = wall.getXEnd() - wall.getXStart();
        double dy = wall.getYEnd() - wall.getYStart();
        return ((piece.getX() - wall.getXStart()) * dx + (piece.getY() - wall.getYStart()) * dy) / Math.hypot(dx, dy);
    }

    /** Разность углов по окружности, радианы, от 0 до π. */
    private static double angleGap(double a, double b) {
        double gap = Math.abs(a - b) % (2 * Math.PI);
        return Math.min(gap, 2 * Math.PI - gap);
    }
}
