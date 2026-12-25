package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.Label;
import com.eteks.sweethome3d.viewcontroller.ExportableView;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.plugin.SH3DMcpPlugin;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import static com.sh3d.mcp.command.handler.TestFixtures.createAccessor;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code restore_checkpoint} внутри {@code batch_commands}.
 *
 * <p>Поведение — по описаниям обеих команд: пакет выполняет подкоманды по порядку, ошибка одной не
 * останавливает остальные, у каждой — свой результат; {@code restore_checkpoint {id}} переходит к точке
 * {@code id} (сцена — как в точке, ответ {@code restoredTo}). Значит, подкоманды после восстановления
 * работают уже с восстановленной сценой, а неудачное восстановление — ошибка этой подкоманды, пакет идёт
 * дальше. Реестр — плагина ({@code SH3DMcpPlugin.createCommandRegistry()}): пакет и точки делят одну ленту,
 * как в приложении.
 *
 * <p>{@code restore_checkpoint} без {@code id} — шаг назад по ленте от текущей позиции; автоточка, которую
 * {@code batch_commands} ставит перед выполнением, — обычная точка ленты, особого случая нет. Поэтому внутри
 * пакета шаг назад ведёт к последней точке до пакета (так и сейчас).
 */
class RestoreCheckpointInBatchTest {

    private Home home;
    private HomeAccessor accessor;
    private CommandRegistry registry;

    @BeforeEach
    void setUp() throws ReflectiveOperationException {
        home = new Home();
        accessor = createAccessor(home);
        Method method = SH3DMcpPlugin.class.getDeclaredMethod("createCommandRegistry", ExportableView.class);
        method.setAccessible(true);
        registry = (CommandRegistry) method.invoke(new SH3DMcpPlugin(), (Object) null);
    }

    @Test
    void commandsAfterARestoreInTheSameBatchWorkOnTheRestoredScene() {
        addLabel("cp0");
        int checkpoint = checkpoint("cp0");
        addLabel("after checkpoint");

        Response batch = dispatch("batch_commands", "commands", Arrays.asList(
                command("add_label", "text", "in batch", "x", 0.0, "y", 0.0),
                command("restore_checkpoint", "id", checkpoint),
                command("add_label", "text", "after restore", "x", 0.0, "y", 0.0)));

        assertTrue(batch.isOk(), batch.getMessage());
        assertEquals(3, ((Number) batch.getData().get("succeeded")).intValue(), String.valueOf(batch.getData()));
        Map<String, Object> restored = results(batch).get(1);
        assertEquals("ok", restored.get("status"), String.valueOf(restored));
        @SuppressWarnings("unchecked")
        Map<String, Object> restoredData = (Map<String, Object>) restored.get("data");
        assertEquals(checkpoint, ((Number) restoredData.get("restoredTo")).intValue());
        assertEquals(new TreeSet<>(Arrays.asList("cp0", "after restore")), labelTexts(),
                "the restore replaces the scene with the checkpoint's; the next subcommand adds to that scene");
    }

    @Test
    void undoInABatchStepsBackFromTheBatchsOwnCheckpointToTheLastCheckpointBeforeTheBatch() {
        addLabel("cp0");
        checkpoint("cp0");
        addLabel("cp1");
        int last = checkpoint("cp1");
        addLabel("after cp1");

        Response batch = dispatch("batch_commands", "commands", Arrays.asList(
                command("add_label", "text", "in batch", "x", 0.0, "y", 0.0),
                command("restore_checkpoint"),
                command("add_label", "text", "after undo", "x", 0.0, "y", 0.0)));

        assertTrue(batch.isOk(), batch.getMessage());
        assertEquals(3, ((Number) batch.getData().get("succeeded")).intValue(), String.valueOf(batch.getData()));
        @SuppressWarnings("unchecked")
        Map<String, Object> undone = (Map<String, Object>) results(batch).get(1).get("data");
        assertEquals(last, ((Number) undone.get("restoredTo")).intValue(),
                "one step back from the batch's own checkpoint is the last checkpoint before the batch");
        assertEquals(new TreeSet<>(Arrays.asList("cp0", "cp1", "after undo")), labelTexts());
    }

    @Test
    void failedRestoreInABatchIsThatSubcommandsErrorAndTheBatchGoesOn() {
        addLabel("cp0");
        checkpoint("cp0");
        Response direct = dispatch("restore_checkpoint", "id", 99);
        assertTrue(direct.isError(), "fixture: checkpoint 99 does not exist");

        Response batch = dispatch("batch_commands", "commands", Arrays.asList(
                command("restore_checkpoint", "id", 99),
                command("add_label", "text", "after failed restore", "x", 0.0, "y", 0.0)));

        assertTrue(batch.isOk(), batch.getMessage());
        List<Map<String, Object>> results = results(batch);
        assertEquals("error", results.get(0).get("status"), String.valueOf(results.get(0)));
        assertEquals(direct.getMessage(), results.get(0).get("message"),
                "a subcommand's error is the command's own error text");
        assertEquals("ok", results.get(1).get("status"), String.valueOf(results.get(1)));
        assertEquals(new TreeSet<>(Arrays.asList("cp0", "after failed restore")), labelTexts());
    }

    // ==================== Helpers ====================

    private void addLabel(String text) {
        Response response = dispatch("add_label", "text", text, "x", 0.0, "y", 0.0);
        assertTrue(response.isOk(), response.getMessage());
    }

    private int checkpoint(String description) {
        Response response = dispatch("checkpoint", "description", description);
        assertTrue(response.isOk(), response.getMessage());
        return ((Number) response.getData().get("id")).intValue();
    }

    private TreeSet<String> labelTexts() {
        TreeSet<String> texts = new TreeSet<>();
        for (Label label : new ArrayList<>(home.getLabels())) {
            texts.add(label.getText());
        }
        return texts;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> results(Response batch) {
        return (List<Map<String, Object>>) batch.getData().get("results");
    }

    private static Map<String, Object> command(String action, Object... keyValues) {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("action", action);
        command.put("params", params(keyValues));
        return command;
    }

    private Response dispatch(String action, Object... keyValues) {
        return registry.dispatch(new Request(action, params(keyValues)), accessor);
    }

    private static Map<String, Object> params(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
