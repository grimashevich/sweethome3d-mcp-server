package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.FurnitureCatalog;
import com.eteks.sweethome3d.model.FurnitureCategory;
import com.eteks.sweethome3d.model.HomePieceOfFurniture;
import com.eteks.sweethome3d.model.UserPreferences;
import com.sh3d.mcp.bridge.HomeAccessor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.sh3d.mcp.command.handler.InputContractTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Пустой каталог настроек отличается от поиска без совпадений в рабочем каталоге. */
class EmptyFurnitureCatalogContractTest {
    private static final String EMPTY_MESSAGE = "furniture catalog is empty";

    static Stream<Arguments> emptyCatalogRequests() {
        return Stream.concat(Stream.of(
                Arguments.of("list_categories", map()),
                Arguments.of("list_furniture_catalog", map()),
                Arguments.of("list_furniture_catalog", map("query", "")),
                Arguments.of("list_furniture_catalog", map("query", EverythingScene.CHAIR)),
                Arguments.of("list_furniture_catalog", map("query", "Предмет без совпадений")),
                Arguments.of("list_furniture_catalog", map("category", "Неизвестная категория")),
                Arguments.of("list_furniture_catalog", map("type", "furniture")),
                Arguments.of("list_furniture_catalog", map("query", "Door", "type", "doorOrWindow"))),
                placementRequests()).flatMap(arguments -> Stream.of(false, true).map(emptyCategory -> {
                    Object[] values = arguments.get();
                    return Arguments.of(values[0], values[1], emptyCategory);
                }));
    }

    static Stream<Arguments> placementRequests() {
        return Stream.of(
                Arguments.of("place_furniture", map("catalogId", "test#chair", "x", 100, "y", 120)),
                Arguments.of("place_furniture", map("name", EverythingScene.CHAIR, "x", 100, "y", 120)),
                Arguments.of("place_door_or_window", map("catalogId", "test#door", "wallId", "$wall")),
                Arguments.of("place_door_or_window", map("name", EverythingScene.DOOR, "wallId", "$wall")));
    }

    @ParameterizedTest(name = "{0} {1}, пустая категория={2}")
    @MethodSource("emptyCatalogRequests")
    void emptyPreferencesCatalogReturnsInstallationHintAndDoesNotChangeScene(
            String command, Map<String, Object> arguments, boolean hasEmptyCategory) {
        EverythingScene scene = new EverythingScene();
        FurnitureCatalog catalog = new FurnitureCatalog();
        if (hasEmptyCategory) {
            // Категория существует, но предметов в ней нет: считать нужно предметы, а не категории.
            catalog = mock(FurnitureCatalog.class);
            when(catalog.getCategories()).thenReturn(Collections.singletonList(new FurnitureCategory("Пустая")));
        }
        assertTrue(catalog.getCategories().stream().allMatch(category -> category.getFurniture().isEmpty()));
        UserPreferences preferences = mock(UserPreferences.class);
        when(preferences.getFurnitureCatalog()).thenReturn(catalog);
        McpClient client = new McpClient(new HomeAccessor(scene.home, preferences));
        String before = ModelDump.of(scene.home);
        List<String> changes = recordChanges(scene.home);
        assertFalse(scene.home.getFurniture().isEmpty(), "Проверяется каталог, даже если на плане уже есть мебель");

        Map<String, Object> result = client.call(command, resolve(arguments, scene));

        assertAll(
                () -> assertEquals(Boolean.TRUE, result.get("isError"), text(result)),
                () -> assertTrue(text(result).contains(EMPTY_MESSAGE), "Нужна причина пустого каталога: " + text(result)),
                () -> assertTrue(text(result).contains("Microsoft Store"), "Нужна подсказка установки: " + text(result)),
                () -> assertFalse(text(result).startsWith("Internal error"), text(result)),
                () -> assertEquals(Collections.emptyList(), changes),
                () -> assertEquals("", ModelDump.diff(before, ModelDump.of(scene.home))));
    }

    @Test
    void nonemptyCatalogStillListsItsCategoriesAndTotalItems() {
        EverythingScene scene = new EverythingScene();
        Map<String, Object> result = new McpClient(scene.accessor).call("list_categories", map());

        assertOkWithoutEmptyHint(result);
        assertEquals(2, ((List<?>) data(result).get("categories")).size());
        assertEquals(2, ((Number) data(result).get("totalItems")).intValue());
    }

    static Stream<Arguments> listingQueries() {
        return Stream.of(
                Arguments.of(map(), 2),
                Arguments.of(map("query", ""), 2),
                Arguments.of(map("query", "chair"), 1),
                Arguments.of(map("query", "Предмет без совпадений"), 0),
                Arguments.of(map("category", "Неизвестная категория"), 0),
                Arguments.of(map("type", "doorOrWindow"), 1),
                Arguments.of(map("query", "Chair", "type", "doorOrWindow"), 0));
    }

    @ParameterizedTest(name = "Непустой каталог: {0}, найдено={1}")
    @MethodSource("listingQueries")
    void nonemptyCatalogKeepsFilteringAndEmptySearchResults(Map<String, Object> arguments, int count) {
        EverythingScene scene = new EverythingScene();
        Map<String, Object> result = new McpClient(scene.accessor).call("list_furniture_catalog", arguments);

        assertOkWithoutEmptyHint(result);
        assertEquals(count, ((List<?>) data(result).get("furniture")).size());
    }

    @ParameterizedTest(name = "Рабочий каталог: {0} {1}")
    @MethodSource("placementRequests")
    void nonemptyCatalogStillPlacesByIdAndByName(String command, Map<String, Object> arguments) {
        EverythingScene scene = new EverythingScene();
        int count = scene.home.getFurniture().size();

        Map<String, Object> result = new McpClient(scene.accessor).call(command, resolve(arguments, scene));

        assertOkWithoutEmptyHint(result);
        assertEquals(count + 1, scene.home.getFurniture().size());
        HomePieceOfFurniture added = scene.home.getFurniture().get(count);
        boolean door = "place_door_or_window".equals(command);
        assertEquals(door ? EverythingScene.DOOR : EverythingScene.CHAIR, added.getName());
        assertEquals(door, added.isDoorOrWindow());
        assertEquals(added.getId(), data(result).get("id"));
    }

    @ParameterizedTest(name = "Нет совпадений: {0} {1}")
    @MethodSource("placementRequests")
    void nonemptyCatalogKeepsOrdinaryNotFoundErrors(String command, Map<String, Object> arguments) {
        EverythingScene scene = new EverythingScene();
        Map<String, Object> missing = resolve(arguments, scene);
        missing.put(missing.containsKey("catalogId") ? "catalogId" : "name", "missing-test-item");
        String before = ModelDump.of(scene.home);

        Map<String, Object> result = new McpClient(scene.accessor).call(command, missing);

        assertAll(
                () -> assertEquals(Boolean.TRUE, result.get("isError"), text(result)),
                () -> assertTrue(text(result).contains("not found"), text(result)),
                () -> assertFalse(text(result).contains(EMPTY_MESSAGE), text(result)),
                () -> assertFalse(text(result).contains("Microsoft Store"), text(result)),
                () -> assertEquals("", ModelDump.diff(before, ModelDump.of(scene.home))));
    }

    private static void assertOkWithoutEmptyHint(Map<String, Object> result) {
        assertEquals(Boolean.FALSE, result.get("isError"), text(result));
        assertFalse(text(result).contains(EMPTY_MESSAGE), text(result));
        assertFalse(text(result).contains("Microsoft Store"), text(result));
    }

    private static Map<String, Object> resolve(Map<String, Object> arguments, EverythingScene scene) {
        Map<String, Object> resolved = new LinkedHashMap<>(arguments);
        if ("$wall".equals(resolved.get("wallId"))) {
            resolved.put("wallId", scene.wall.getId());
        }
        return resolved;
    }
}
