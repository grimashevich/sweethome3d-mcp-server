package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.FurnitureCatalog;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandHandler;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Map;
import java.util.stream.Stream;

import static com.sh3d.mcp.command.handler.InputContractTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Пределы действуют и при прямом вызове: до обращения к мосту и входа в EDT. */
class DirectInputLimitsTest {
    static Stream<Arguments> oversizedInputs() {
        // Превышение достаточно мало, чтобы округление в float скрыло его.
        double large = 100000.0001;
        double oversized = 100000.5;
        return Stream.of(
                Arguments.of("add_dimension_line", "offset",
                        map("xStart", 0, "yStart", 0, "xEnd", 500, "yEnd", 0, "offset", large)),
                Arguments.of("add_label", "x", map("text", "Label", "x", large, "y", 0)),
                Arguments.of("add_level", "elevation", map("name", "First", "elevation", large)),
                Arguments.of("create_room_polygon", "points[2].x", map("points", list(
                        map("x", 0, "y", 0), map("x", 500, "y", 0), map("x", large, "y", 400)))),
                Arguments.of("create_wall", "xEnd",
                        map("xStart", 0, "yStart", 0, "xEnd", large, "yEnd", 0)),
                Arguments.of("create_walls", "wallHeight",
                        map("x", 0, "y", 0, "width", 500, "height", 400, "wallHeight", large)),
                Arguments.of("duplicate_objects", "offsetX", map("ids", list("item"), "offsetX", large)),
                Arguments.of("generate_shape", "vertices[2][2]", map("mode", "mesh", "vertices", list(
                        list(0, 0, 0), list(100, 0, 0), list(0, 100, large)), "triangles", list(list(0, 1, 2)))),
                Arguments.of("generate_shape", "uvs[0][0]", map("mode", "mesh", "vertices", list(
                        list(0, 0, 0), list(100, 0, 0), list(0, 100, 0)), "triangles", list(list(0, 1, 2)),
                        "uvs", list(list(oversized, 0), list(100, 0), list(0, 100)), "texture", "/unused.png")),
                Arguments.of("generate_shape", "textureWidth", map("mode", "mesh", "vertices", list(
                        list(0, 0, 0), list(100, 0, 0), list(0, 100, 0)), "triangles", list(list(0, 1, 2)),
                        "uvs", list(list(0, 0), list(100, 0), list(0, 100)), "texture", "/unused.png",
                        "textureWidth", oversized)),
                Arguments.of("export_video", "keyframes[0].x", map("keyframes", list(
                        map("x", oversized, "y", 0, "z", 170, "yaw", 0, "pitch", 0),
                        map("x", 100, "y", 0, "z", 170, "yaw", 0, "pitch", 0)), "framesDir", "/unused")),
                Arguments.of("export_video", "keyframes[0].lookAt.x", map("keyframes", list(
                        map("x", 0, "y", 0, "z", 170, "lookAt", map("x", oversized, "y", 100, "z", 0)),
                        map("x", 100, "y", 0, "z", 170, "lookAt", map("x", 100, "y", 100, "z", 0))),
                        "framesDir", "/unused")),
                Arguments.of("modify_dimension_line", "offset", map("id", "line", "offset", large)),
                Arguments.of("modify_furniture", "x", map("id", "chair", "x", large)),
                Arguments.of("modify_label", "x", map("id", "label", "x", large)),
                Arguments.of("modify_wall", "xStart", map("id", "wall", "xStart", large, "color", "#FF0000")),
                Arguments.of("place_door_or_window", "elevation",
                        map("name", "Door", "wallId", "wall", "elevation", large)),
                Arguments.of("place_furniture", "x", map("name", "Chair", "x", large, "y", 0)),
                Arguments.of("render_photo", "x", map("x", large)),
                Arguments.of("set_camera", "lookAt.x",
                        map("mode", "observer", "lookAt", map("x", large, "y", 0, "z", 0))));
    }

    @ParameterizedTest(name = "Прямой вызов {0}: {1}")
    @MethodSource("oversizedInputs")
    void oversizedCentimetersNeverReachTheAccessor(String command, String path, Map<String, Object> params) {
        HomeAccessor accessor = mock(HomeAccessor.class);
        CommandRegistry registry = registry();
        CommandHandler handler = registry.getHandlers().get(command);

        Response direct = handler.execute(new Request(command, params), accessor);
        Response dispatched = registry.dispatch(new Request(command, params), accessor);

        assertTrue(direct.isError());
        assertTrue(direct.getMessage().contains(path), direct.getMessage());
        assertTrue(direct.getMessage().contains("100000"), direct.getMessage());
        assertEquals(direct.getMessage(), dispatched.getMessage());
        verifyNoInteractions(accessor);
    }

    static Stream<Object> oversizedArcs() {
        return Stream.of(270.000001, -270.000001, "270.000001", "-270.000001");
    }

    @ParameterizedTest
    @MethodSource("oversizedArcs")
    void oversizedArcNeverReachesTheAccessor(Object degrees) {
        HomeAccessor accessor = mock(HomeAccessor.class);
        Response response = new ModifyWallHandler().execute(new Request("modify_wall",
                map("id", "wall", "xStart", 25, "height", 300, "arcExtent", degrees)), accessor);

        assertTrue(response.isError());
        assertTrue(response.getMessage().contains("arcExtent"), response.getMessage());
        assertTrue(response.getMessage().contains("270"), response.getMessage());
        verifyNoInteractions(accessor);
    }

    static Stream<Arguments> emptyCatalogCommands() {
        return Stream.of(
                Arguments.of("list_categories", map()),
                Arguments.of("list_furniture_catalog", map("query", "Chair")),
                Arguments.of("place_furniture", map("name", "Chair", "x", 0, "y", 0)),
                Arguments.of("place_door_or_window", map("catalogId", "door", "wallId", "wall")));
    }

    @ParameterizedTest
    @MethodSource("emptyCatalogCommands")
    void directCatalogCommandsReturnTheInstallationHint(String command, Map<String, Object> params) {
        HomeAccessor accessor = mock(HomeAccessor.class);
        when(accessor.getFurnitureCatalog()).thenReturn(new FurnitureCatalog());
        CommandHandler handler = registry().getHandlers().get(command);

        Response response = handler.execute(new Request(command, params), accessor);

        assertTrue(response.isError());
        assertTrue(response.getMessage().contains("furniture catalog is empty"), response.getMessage());
        assertTrue(response.getMessage().contains("Microsoft Store"), response.getMessage());
        assertTrue(response.getMessage().contains("https://www.sweethome3d.com"), response.getMessage());
        verify(accessor).getFurnitureCatalog();
        verifyNoMoreInteractions(accessor);
    }
}
