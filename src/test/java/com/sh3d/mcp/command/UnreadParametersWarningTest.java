package com.sh3d.mcp.command;

import com.eteks.sweethome3d.model.Home;
import com.sh3d.mcp.bridge.CheckpointManager;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.handler.AddLabelHandler;
import com.sh3d.mcp.command.handler.BatchCommandsHandler;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Контракт предупреждения о неиспользованных параметрах.
 *
 * <p>Успешный ответ команды несёт {@code _warnings: ["Unknown parameters ignored: [...]"]}, где перечислен
 * каждый переданный параметр, который обработчик не прочитал на пройденном пути, — объявлен он в схеме
 * команды или нет. Предварительная проверка параметров в реестре (например, типов) прочитанным его не делает.
 * Прочитанный обработчиком параметр в предупреждение не попадает.
 *
 * <p>Пример: {@code add_label} без {@code fontSize} и без шрифта по умолчанию в настройках стиль не строит,
 * поэтому {@code alignment} и {@code bold} он не читает — оба должны попасть в предупреждение.
 * Пакет {@code batch_commands} кладёт ответ подкоманды в {@code results[i].data} как есть, вместе с её
 * {@code _warnings}.
 */
class UnreadParametersWarningTest {

    private static final String PREFIX = "Unknown parameters ignored: ";

    private CommandRegistry registry;
    private HomeAccessor accessor;
    private Home home;

    @BeforeEach
    void setUp() {
        home = new Home();
        // Без настроек: шрифта по умолчанию нет, стиль подписи без fontSize не строится.
        accessor = new HomeAccessor(home, null);
        registry = new CommandRegistry();
        registry.register("add_label", new AddLabelHandler());
        registry.register("batch_commands", new BatchCommandsHandler(registry, new CheckpointManager()));
    }

    @Test
    void declaredButUnreadParametersAreAllListedInTheWarning() {
        Response resp = registry.dispatch(new Request("add_label", labelParams()), accessor);

        assertTrue(resp.isOk(), "add_label must succeed: " + resp.getMessage());
        assertEquals(1, home.getLabels().size());
        Set<String> ignored = ignoredParameters(resp.getData());
        assertTrue(ignored.contains("alignment"),
                "alignment is not read without fontSize and must be reported, got " + ignored);
        assertTrue(ignored.contains("bold"),
                "bold is not read without fontSize and must be reported, got " + ignored);
    }

    @Test
    void declaredButUnreadParametersAreListedInTheWarningOfABatchSubcommand() {
        Map<String, Object> command = new LinkedHashMap<>();
        command.put("action", "add_label");
        command.put("params", labelParams());
        Map<String, Object> batchParams = new LinkedHashMap<>();
        batchParams.put("commands", Collections.singletonList(command));

        Response resp = registry.dispatch(new Request("batch_commands", batchParams), accessor);

        assertTrue(resp.isOk(), "batch_commands must succeed: " + resp.getMessage());
        List<?> results = (List<?>) resp.getData().get("results");
        assertEquals(1, results.size());
        Map<?, ?> result = (Map<?, ?>) results.get(0);
        assertEquals("ok", result.get("status"), "subcommand must succeed: " + result);
        assertEquals(1, home.getLabels().size());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        Set<String> ignored = ignoredParameters(data);
        assertTrue(ignored.contains("alignment"),
                "alignment is not read without fontSize and must be reported, got " + ignored);
        assertTrue(ignored.contains("bold"),
                "bold is not read without fontSize and must be reported, got " + ignored);
    }

    @Test
    void undeclaredKeyIsReportedAndReadStringParameterIsNot() {
        Map<String, Object> params = labelParams();
        params.put("zzz", "anything");

        Response resp = registry.dispatch(new Request("add_label", params), accessor);

        assertTrue(resp.isOk(), "add_label must succeed: " + resp.getMessage());
        Set<String> ignored = ignoredParameters(resp.getData());
        assertTrue(ignored.contains("zzz"), "an undeclared key must be reported, got " + ignored);
        assertFalse(ignored.contains("text"), "text is read by the handler and must not be reported");
        assertFalse(ignored.contains("x"), "x is read by the handler and must not be reported");
        assertFalse(ignored.contains("y"), "y is read by the handler and must not be reported");
    }

    // ==================== Helpers ====================

    /** Подпись без fontSize: alignment и bold на этом пути не читаются. */
    private static Map<String, Object> labelParams() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("text", "A");
        params.put("x", 1.0);
        params.put("y", 2.0);
        params.put("alignment", "LEFT");
        params.put("bold", true);
        return params;
    }

    /** Имена из единственного предупреждения «Unknown parameters ignored: [a, b]». */
    private static Set<String> ignoredParameters(Map<String, Object> data) {
        assertNotNull(data, "response data must be present");
        Object warnings = data.get("_warnings");
        assertInstanceOf(List.class, warnings, "_warnings must be present, data: " + data);
        List<?> list = (List<?>) warnings;
        assertEquals(1, list.size(), "exactly one warning expected: " + list);
        String warning = String.valueOf(list.get(0));
        assertTrue(warning.startsWith(PREFIX + "[") && warning.endsWith("]"),
                "unexpected warning format: " + warning);
        String names = warning.substring(PREFIX.length() + 1, warning.length() - 1);
        return new HashSet<>(Arrays.asList(names.split(",\\s*")));
    }
}
