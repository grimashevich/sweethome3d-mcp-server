package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.sh3d.mcp.bridge.CheckpointManager;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import static com.sh3d.mcp.command.handler.TestFixtures.createAccessor;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Сбой замены сцены в {@code restore_checkpoint} — ответ-ошибка
 * с понятным текстом, в том числе когда исключение пришло без сообщения
 * ({@code getMessage() == null}): текст ошибки непустой и называет хотя бы класс исключения, а не пустую
 * строку и не «null».
 *
 * <p>Замена сцены падает от слушателя модели, как в {@link CheckpointStableIdTest}: он бросает исключение на
 * первом изменении коллекций дома после взвода, не зная, как именно команда заменяет сцену.
 */
class RestoreCheckpointFailureMessageTest {

    /** Исключение без сообщения; имя класса — то, что ответ обязан назвать. */
    static final class SceneReplacementWithoutMessage extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private Home home;
    private HomeAccessor accessor;
    private CommandRegistry registry;
    private boolean armed;
    private Supplier<RuntimeException> failure;

    @BeforeEach
    void setUp() {
        home = new Home();
        accessor = createAccessor(home);
        CheckpointManager manager = new CheckpointManager();
        registry = new CommandRegistry();
        registry.register("checkpoint", new CheckpointHandler(manager));
        registry.register("restore_checkpoint", new RestoreCheckpointHandler(manager));

        checkpoint("cp0");
        checkpoint("cp1");
        checkpoint("cp2");
        armFailureOnNextSceneChange();
    }

    @Test
    void failureWithoutAMessageIsReportedWithTheExceptionClassById() {
        failure = SceneReplacementWithoutMessage::new;

        Response response = dispatch("restore_checkpoint", "id", 0);

        assertFailureNamed(response, SceneReplacementWithoutMessage.class.getSimpleName());
    }

    @Test
    void failureWithoutAMessageIsReportedWithTheExceptionClassOnUndo() {
        failure = SceneReplacementWithoutMessage::new;

        Response response = dispatch("restore_checkpoint");

        assertFailureNamed(response, SceneReplacementWithoutMessage.class.getSimpleName());
    }

    /** Без сообщения у стандартного исключения JDK — то же правило. */
    @Test
    void jdkExceptionWithoutAMessageIsReportedWithItsClass() {
        failure = IllegalStateException::new;

        Response response = dispatch("restore_checkpoint", "id", 1);

        assertFailureNamed(response, "IllegalStateException");
    }

    /** Сообщение исключения доходит до ответа. */
    @Test
    void failureWithAMessageIsReportedWithThatMessage() {
        failure = () -> new IllegalStateException("simulated failure while the scene is replaced");

        Response response = dispatch("restore_checkpoint", "id", 0);

        assertTrue(response.isError(), "a failed replacement must be answered with an error");
        assertNotNull(response.getMessage());
        assertTrue(response.getMessage().contains("simulated failure while the scene is replaced"),
                "the cause must reach the answer, got: " + response.getMessage());
    }

    // ==================== Helpers ====================

    private void assertFailureNamed(Response response, String exceptionClass) {
        assertTrue(response.isError(), "a failed replacement must be answered with an error, got "
                + response.getData());
        String message = response.getMessage();
        assertNotNull(message, "the error must have a text");
        assertFalse(message.trim().isEmpty(), "the error text must not be empty");
        assertNotEquals("null", message.trim(), "the error text must not be 'null'");
        assertTrue(message.contains(exceptionClass),
                "an exception without a message must be reported at least by its class (" + exceptionClass
                        + "), got: '" + message + "'");
    }

    /**
     * Слушатель любой коллекции модели бросает исключение {@link #failure} на первом изменении после взвода.
     * Срабатывает один раз.
     */
    private void armFailureOnNextSceneChange() {
        Runnable bomb = () -> {
            if (armed) {
                armed = false;
                throw failure.get();
            }
        };
        home.addWallsListener(ev -> bomb.run());
        home.addRoomsListener(ev -> bomb.run());
        home.addFurnitureListener(ev -> bomb.run());
        home.addLabelsListener(ev -> bomb.run());
        home.addDimensionLinesListener(ev -> bomb.run());
        home.addPolylinesListener(ev -> bomb.run());
        home.addLevelsListener(ev -> bomb.run());
        armed = true;
    }

    /** Сцена с одной надписью {@code marker} и точка на ней. */
    private void checkpoint(String marker) {
        for (Label label : new ArrayList<>(home.getLabels())) {
            home.deleteLabel(label);
        }
        home.addLabel(new Label(marker, 0, 0));
        Response response = dispatch("checkpoint", "description", marker);
        assertTrue(response.isOk(), response.getMessage());
    }

    private Response dispatch(String action, Object... keyValues) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            params.put((String) keyValues[i], keyValues[i + 1]);
        }
        return registry.dispatch(new Request(action, params), accessor);
    }
}
