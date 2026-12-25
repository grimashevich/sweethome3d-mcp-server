package com.sh3d.mcp.http;

import com.sh3d.mcp.SpecLogCapture;
import com.sh3d.mcp.SpecLogLines;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.http.SpecHttpSupport.Fixture;
import com.sh3d.mcp.http.SpecHttpSupport.RawRequest;
import com.sh3d.mcp.http.SpecHttpSupport.RawResponse;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static com.sh3d.mcp.SpecLogLines.MARKER;
import static com.sh3d.mcp.http.SpecHttpSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.*;

/**
 * Журнал {@link McpRequestHandler} без подделки строк: заголовок {@code Mcp-Session-Id} из {@code DELETE} и метод
 * JSON-RPC (запись уровня FINE) попадают в журнал одной строкой, управляющие символы в них экранированы обратимо.
 * Отказ обработчика на {@code HEAD} — без тела и без объявленной длины.
 */
class McpRequestHandlerLogSpecTest {

    @TempDir
    Path dir;

    // ==================== Заглушка обмена ====================

    /**
     * Заглушка {@link HttpExchange} для обработчика. Заголовки запроса отдаются как есть: {@link Headers} новых JDK
     * не принимает CR, LF и символы старше U+00FF, а контракт касается любого значения заголовка.
     */
    private static final class StubExchange {
        final HttpExchange exchange = mock(HttpExchange.class);
        final Map<String, String> request = new HashMap<>();
        final Headers response = new Headers();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();

        StubExchange(String method, String requestBody) {
            Headers requestHeaders = new Headers() {
                @Override
                public String getFirst(String key) {
                    return request.get(key.toLowerCase(Locale.ROOT));
                }

                @Override
                public List<String> get(Object key) {
                    String value = key instanceof String ? request.get(((String) key).toLowerCase(Locale.ROOT)) : null;
                    return value == null ? null : Collections.singletonList(value);
                }

                @Override
                public boolean containsKey(Object key) {
                    return get(key) != null;
                }
            };
            byte[] bytes = requestBody == null ? new byte[0] : requestBody.getBytes(StandardCharsets.UTF_8);
            when(exchange.getRequestHeaders()).thenReturn(requestHeaders);
            when(exchange.getResponseHeaders()).thenReturn(response);
            when(exchange.getResponseBody()).thenReturn(body);
            when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(bytes));
            when(exchange.getRequestMethod()).thenReturn(method);
            when(exchange.getRequestURI()).thenReturn(URI.create("/mcp"));
            when(exchange.getProtocol()).thenReturn("HTTP/1.1");
        }

        StubExchange header(String name, String value) {
            request.put(name.toLowerCase(Locale.ROOT), value);
            return this;
        }
    }

    private static McpRequestHandler newHandler() {
        return new McpRequestHandler(new CommandRegistry(), mock(HomeAccessor.class));
    }

    /** Записи журнала самого обработчика — то, что попадёт в sh3d-mcp.log. */
    private static List<String> handlerRecords(SpecLogCapture log) {
        List<String> result = new ArrayList<>();
        for (String text : log.texts()) {
            if (text.contains(McpRequestHandler.class.getName())) {
                result.add(text);
            }
        }
        return result;
    }

    /** Строка JSON: каждый управляющий символ, разделитель строк, кавычка и обратная косая — экранированы. */
    private static String jsonString(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            if (SpecLogLines.breaksLine(c) || c == '"' || c == '\\') {
                sb.append(String.format("\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    // ==================== Mcp-Session-Id в DELETE ====================

    // Идентификатор сессии из заголовка DELETE пишется в журнал (INFO) одной строкой и восстанавливается из записи.
    @Test
    void deleteLogsTheSessionIdOnOneLine() {
        List<Executable> checks = new ArrayList<>();
        for (char c : SpecLogLines.INJECTED) {
            String sessionId = "session" + c + "SEVERE:" + MARKER;
            checks.add(() -> {
                try (SpecLogCapture log = new SpecLogCapture()) {
                    StubExchange e = new StubExchange("DELETE", null).header("Mcp-Session-Id", sessionId);

                    newHandler().handle(e.exchange);

                    SpecLogLines.assertLoggedOnOneLine(handlerRecords(log), sessionId);
                }
            });
        }
        String combined = "x\u0085" + MARKER + "\u001b[2K";
        checks.add(() -> {
            try (SpecLogCapture log = new SpecLogCapture()) {
                StubExchange e = new StubExchange("DELETE", null).header("Mcp-Session-Id", combined);

                newHandler().handle(e.exchange);

                SpecLogLines.assertLoggedOnOneLine(handlerRecords(log), combined);
            }
        });
        assertAll(checks);
    }

    // Некоторые версии JDK отклоняют управляющие символы в значении заголовка. Штатный DELETE с обычным
    // идентификатором неизвестной сессии должен пройти до обработчика и попасть в его журнал.
    @Test
    void liveDeleteLogsTheSessionIdOnOneLine() throws Exception {
        String unknownSession = "00000000-0000-0000-0000-000000000000";
        String[] values = {
            unknownSession,
            "x\u0085" + MARKER + "\u001b[2K",
            "x\u001b[2KSEVERE:" + MARKER,
            "x\u0085SEVERE:" + MARKER,
            "x\u0000" + MARKER,
            "x\u007f" + MARKER,
            "x\u0001" + MARKER,
            "x\u009b2K" + MARKER,
            "xâ\u0080¨" + MARKER,
        };
        try (Fixture f = start(dir, false)) {
            List<Executable> checks = new ArrayList<>();
            for (String value : values) {
                checks.add(() -> {
                    try (SpecLogCapture log = new SpecLogCapture()) {
                        RawResponse r = send(f.port, new RawRequest("DELETE", "/mcp")
                                .header("Host: " + f.hostHeader()).header("Mcp-Session-Id: " + value));

                        if (!unknownSession.equals(value) && JdkHttpRejection.check(r, log, value,
                                "Failed to parse headers: Invalid character in request header")) {
                            return;
                        }
                        assertEquals(200, r.status, SpecLogLines.visible(value) + ": " + r);
                        SpecLogLines.assertLoggedOnOneLine(handlerRecords(log), value);
                    }
                });
            }
            assertAll(checks);
        }
    }

    // ==================== Метод JSON-RPC в записи FINE ====================

    // При уровне FINE обработчик пишет метод JSON-RPC из тела запроса: управляющие символы из строки JSON
    // (после разбора — настоящие CR, LF, ESC…) остаются в одной строке и восстанавливаются из записи.
    @Test
    void fineLogOfTheJsonRpcMethodStaysOnOneLine() {
        Logger handlerLogger = Logger.getLogger(McpRequestHandler.class.getName());
        Level previous = handlerLogger.getLevel();
        handlerLogger.setLevel(Level.FINE);
        try {
            List<Executable> checks = new ArrayList<>();
            List<String> methods = new ArrayList<>();
            for (char c : SpecLogLines.INJECTED) {
                methods.add("tools/list" + c + "SEVERE: " + MARKER);
            }
            methods.add("x\nSEVERE: " + MARKER + "\u001b[2K");
            for (String method : methods) {
                checks.add(() -> {
                    try (SpecLogCapture log = new SpecLogCapture()) {
                        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":" + jsonString(method) + "}";
                        StubExchange e = new StubExchange("POST", body);

                        newHandler().handle(e.exchange);

                        List<String> records = handlerRecords(log);
                        assertFalse(records.isEmpty(), "the JSON-RPC method must be logged at FINE: "
                                + SpecLogLines.visible(method));
                        SpecLogLines.assertLoggedOnOneLine(records, method);
                    }
                });
            }
            assertAll(checks);
        } finally {
            handlerLogger.setLevel(previous);
        }
    }

    // Идентификатор JSON-RPC из той же записи FINE — тоже данные запроса: строковый id с управляющими символами
    // остаётся в одной строке и восстанавливается из записи.
    @Test
    void fineLogOfTheJsonRpcIdStaysOnOneLine() {
        Logger handlerLogger = Logger.getLogger(McpRequestHandler.class.getName());
        Level previous = handlerLogger.getLevel();
        handlerLogger.setLevel(Level.FINE);
        try {
            List<Executable> checks = new ArrayList<>();
            for (char c : SpecLogLines.INJECTED) {
                String id = "req" + c + "SEVERE: " + MARKER;
                checks.add(() -> {
                    try (SpecLogCapture log = new SpecLogCapture()) {
                        String body = "{\"jsonrpc\":\"2.0\",\"id\":" + jsonString(id) + ",\"method\":\"ping\"}";
                        StubExchange e = new StubExchange("POST", body);

                        newHandler().handle(e.exchange);

                        verify(e.exchange).sendResponseHeaders(eq(200), longThat(len -> len > 0));
                        SpecLogLines.assertLoggedOnOneLine(handlerRecords(log), id);
                    }
                });
            }
            assertAll(checks);
        } finally {
            handlerLogger.setLevel(previous);
        }
    }

    // ==================== Версия клиента в записи initialize ====================

    // Обработчик пишет в журнал (INFO) версию протокола клиента из тела initialize: управляющие символы в ней
    // остаются в одной строке и восстанавливаются из записи.
    @Test
    void initializeLogsTheClientVersionOnOneLine() {
        List<Executable> checks = new ArrayList<>();
        for (char c : SpecLogLines.INJECTED) {
            String version = "2025-03-26" + c + "SEVERE: " + MARKER;
            checks.add(() -> {
                try (SpecLogCapture log = new SpecLogCapture()) {
                    String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                            + "\"protocolVersion\":" + jsonString(version) + ",\"capabilities\":{}}}";
                    StubExchange e = new StubExchange("POST", body);

                    newHandler().handle(e.exchange);

                    assertNotNull(e.response.getFirst("Mcp-Session-Id"), "precondition: a session was opened");
                    SpecLogLines.assertLoggedOnOneLine(handlerRecords(log), version);
                }
            });
        }
        assertAll(checks);
    }

    // Живой сервер: initialize с верным Host — без токена в режиме по умолчанию, то есть любой локальный процесс.
    @Test
    void liveInitializeLogsTheClientVersionOnOneLine() throws Exception {
        String version = "2025-03-26\nSEVERE: " + MARKER + "\u001b[2K\u0085";
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                + "\"protocolVersion\":" + jsonString(version) + ",\"capabilities\":{}}}";
        try (Fixture f = start(dir, false); SpecLogCapture log = new SpecLogCapture()) {
            RawResponse r = send(f.port, post(f.hostHeader(), body));

            assertEquals(200, r.status, r.toString());
            // запись о сессии идёт в потоке сервера после отправки ответа — ждём её
            for (int i = 0; i < 100 && !String.valueOf(log.texts()).contains(MARKER); i++) {
                Thread.sleep(20);
            }
            SpecLogLines.assertLoggedOnOneLine(handlerRecords(log), version);
        }
    }

    // ==================== HEAD на обработчике ====================

    // Страховка: HEAD, прошедший фильтр, обработчик отклоняет (405) без тела и без объявленной длины.
    @Test
    void headRefusalByTheHandlerDeclaresNoBodyAndWritesNone() throws Exception {
        StubExchange e = new StubExchange("HEAD", null);

        newHandler().handle(e.exchange);

        verify(e.exchange).sendResponseHeaders(405, -1L);
        verify(e.exchange, never()).sendResponseHeaders(eq(405), longThat(len -> len != -1L));
        assertEquals(0, e.body.size(), "a HEAD response must carry no body bytes");
    }

    /** Предупреждения встроенного HTTP-сервера JDK про HEAD («content length for a HEAD request»). */
    private static final class JdkHeadWarnings implements AutoCloseable {
        private final Logger logger = Logger.getLogger("com.sun.net.httpserver");
        private final Level previousLevel = logger.getLevel();
        final List<String> warnings = Collections.synchronizedList(new ArrayList<>());
        private final Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                String message = String.valueOf(record.getMessage());
                if (record.getLevel().intValue() >= Level.WARNING.intValue() && message.contains("HEAD")) {
                    warnings.add(message);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        JdkHeadWarnings() {
            handler.setLevel(Level.ALL);
            logger.addHandler(handler);
            logger.setLevel(Level.ALL);
        }

        @Override
        public void close() {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }
    }

    // Страховка на живом сервере: HEAD с верным Host проходит фильтр, обработчик отвечает 405, сервер JDK не
    // получает длину тела (нет его предупреждения), обработчик не падает в ошибку.
    @Test
    void liveHeadRefusedByTheHandlerPassesNoBodyLength() throws Exception {
        try (Fixture f = start(dir, false); JdkHeadWarnings jdk = new JdkHeadWarnings();
             SpecLogCapture log = new SpecLogCapture()) {
            RawResponse r = send(f.port, new RawRequest("HEAD", "/mcp").header("Host: " + f.hostHeader()));

            assertEquals(405, r.status, r.toString());
            // запись предупреждения идёт в потоке сервера после отправки заголовков — даём ей завершиться
            Thread.sleep(200);
            assertEquals(Collections.emptyList(), jdk.warnings);
            for (String w : log.warnings()) {
                assertFalse(w.contains("Error handling MCP request"), w);
            }
        }
    }
}
