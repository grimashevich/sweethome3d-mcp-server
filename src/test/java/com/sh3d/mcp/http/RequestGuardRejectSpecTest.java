package com.sh3d.mcp.http;

import com.sh3d.mcp.SpecLogCapture;
import com.sh3d.mcp.SpecLogLines;
import com.sh3d.mcp.http.SpecHttpSupport.Fixture;
import com.sh3d.mcp.http.SpecHttpSupport.RawRequest;
import com.sh3d.mcp.http.SpecHttpSupport.RawResponse;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import static com.sh3d.mcp.http.SpecHttpSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.longThat;
import static org.mockito.Mockito.*;

/**
 * Отказы {@link RequestGuard}: поставщик токена, вернувший {@code null}, отклоняет каждый запрос (javadoc
 * конструктора); путь запроса не подделывает строки журнала; отказ на {@code HEAD} — без тела и без объявленной
 * длины тела.
 */
class RequestGuardRejectSpecTest {

    private static final int PORT = 9877;
    private static final String GOOD_HOST = "127.0.0.1:" + PORT;
    private static final String MARKER = "FORGED-ENTRY";

    @TempDir
    Path dir;

    // ==================== Заглушка обмена ====================

    /** Заглушка {@link HttpExchange}: заголовки запроса, метод, путь; тело ответа пишется в {@link #body}. */
    private static final class StubExchange {
        final HttpExchange exchange = mock(HttpExchange.class);
        final Headers request = new Headers();
        final Headers response = new Headers();
        final ByteArrayOutputStream body = new ByteArrayOutputStream();

        StubExchange(String method, String rawPath) {
            when(exchange.getRequestHeaders()).thenReturn(request);
            when(exchange.getResponseHeaders()).thenReturn(response);
            when(exchange.getResponseBody()).thenReturn(body);
            when(exchange.getRequestMethod()).thenReturn(method);
            when(exchange.getRequestURI()).thenReturn(URI.create(rawPath));
            when(exchange.getProtocol()).thenReturn("HTTP/1.1");
        }

        StubExchange header(String name, String value) {
            request.add(name, value);
            return this;
        }
    }

    /** Цепочка, которая только считает, дошёл ли запрос до обработчика MCP. */
    private static final class CountingChain {
        final AtomicInteger handled = new AtomicInteger();
        final Filter.Chain chain = new Filter.Chain(Collections.emptyList(), exchange -> handled.incrementAndGet());
    }

    /** Причина отказа и как её получить на заглушке. */
    private enum Reason {
        HOST(403) {
            @Override
            void apply(StubExchange e) {
                e.header("Host", "evil.example:" + PORT);
            }
        },
        ORIGIN(403) {
            @Override
            void apply(StubExchange e) {
                e.header("Host", GOOD_HOST).header("Origin", "http://evil.example");
            }
        },
        TOKEN(401) {
            @Override
            void apply(StubExchange e) {
                e.header("Host", GOOD_HOST);
            }
        },
        SIZE(413) {
            @Override
            void apply(StubExchange e) {
                e.header("Host", GOOD_HOST).header("Content-Length", "99999999999");
            }
        };

        final int status;

        Reason(int status) {
            this.status = status;
        }

        abstract void apply(StubExchange e);

        /** Для отказа по токену нужен включённый токен; остальные причины проверяются и без него. */
        RequestGuard guard() {
            return this == TOKEN ? new RequestGuard(PORT, () -> "expected-token", () -> true)
                    : new RequestGuard(PORT, null);
        }
    }

    // ==================== 1. Поставщик токена вернул null ====================

    // Javadoc конструктора: «A supplier returning null rejects every request» — ни один вариант Authorization
    // не проходит, обработчик MCP не вызывается, ответ — 401 (порядок проверок из javadoc класса).
    @ParameterizedTest(name = "Authorization: [{0}]")
    @ValueSource(strings = {"<none>", "Bearer ", "Bearer null", "Bearer x", "bearer x", "Bearer  ", "Basic eDp4"})
    void nullTokenFromSupplierRejectsEveryRequest(String authorization) throws Exception {
        List<RequestGuard> guards = new ArrayList<>();
        guards.add(new RequestGuard(PORT, () -> null));
        guards.add(new RequestGuard(PORT, () -> null, () -> true));
        for (RequestGuard guard : guards) {
            StubExchange e = new StubExchange("POST", "/mcp").header("Host", GOOD_HOST);
            if (!"<none>".equals(authorization)) {
                e.header("Authorization", authorization);
            }
            CountingChain chain = new CountingChain();

            guard.doFilter(e.exchange, chain.chain);

            assertEquals(0, chain.handled.get(), "a null token must not let the request through: " + authorization);
            verify(e.exchange).sendResponseHeaders(eq(401), anyLong());
        }
    }

    // Поставщик, который стал возвращать null уже после выдачи токена (хранилище пропало), — тоже отказ.
    @Test
    void tokenThatBecomesNullRejectsTheTokenThatWorkedBefore() throws Exception {
        String[] current = {"token-value"};
        Supplier<String> supplier = () -> current[0];
        RequestGuard guard = new RequestGuard(PORT, supplier, () -> true);

        StubExchange before = new StubExchange("POST", "/mcp").header("Host", GOOD_HOST)
                .header("Authorization", "Bearer token-value");
        CountingChain passed = new CountingChain();
        guard.doFilter(before.exchange, passed.chain);
        assertEquals(1, passed.handled.get(), "precondition: the token is accepted while it is supplied");

        current[0] = null;
        StubExchange after = new StubExchange("POST", "/mcp").header("Host", GOOD_HOST)
                .header("Authorization", "Bearer token-value");
        CountingChain refused = new CountingChain();
        guard.doFilter(after.exchange, refused.chain);

        assertEquals(0, refused.handled.get());
        verify(after.exchange).sendResponseHeaders(eq(401), anyLong());
    }

    // ==================== 5. Журнал без подделки строк ====================

    // Пути с переводом строки и управляющими символами (в том числе ESC — подделка вывода терминала, NEL и
    // разделители строк Unicode). Пробел закодирован: в строке запроса он недопустим.
    private static final String[] INJECTIONS = {
        "%0D%0A2026-10-22%20SEVERE%20" + MARKER,
        "%0A" + MARKER,
        "%0D" + MARKER,
        "%00" + MARKER,
        "%09" + MARKER,
        "%1B%5B2K" + MARKER,
        "%7F" + MARKER,
        "%C2%85" + MARKER,
        "%E2%80%A8" + MARKER,
        "%E2%80%A9" + MARKER,
    };

    /** Символ, который в журнале начинает новую строку или управляет выводом. */
    private static boolean breaksLogLine(char c) {
        return Character.isISOControl(c) || c == ' ' || c == ' ';
    }

    private static void assertSingleCleanLine(List<String> texts, String payload) {
        assertFalse(texts.isEmpty(), "the refusal must be logged: " + payload);
        boolean markerSeen = false;
        for (String text : texts) {
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                assertFalse(breaksLogLine(c), String.format(
                        "log record carries U+%04X from the request path %s: %s", (int) c, payload, escape(text)));
            }
            markerSeen |= text.contains(MARKER);
        }
        assertTrue(markerSeen, "the request path must still be logged (escaped or raw): " + texts);
    }

    private static String escape(String text) {
        StringBuilder sb = new StringBuilder();
        for (char c : text.toCharArray()) {
            sb.append(breaksLogLine(c) ? String.format("\\u%04X", (int) c) : String.valueOf(c));
        }
        return sb.toString();
    }

    /** Записи журнала самого фильтра — то, что попадёт в sh3d-mcp.log. */
    private static List<String> guardRecords(SpecLogCapture log) {
        List<String> result = new ArrayList<>();
        for (String text : log.texts()) {
            if (text.contains(RequestGuard.class.getName())) {
                result.add(text);
            }
        }
        return result;
    }

    // Каждая причина отказа пишет в журнал путь запроса одной строкой, без управляющих символов.
    @ParameterizedTest(name = "{0}")
    @EnumSource(Reason.class)
    void rejectionLogKeepsTheRequestPathOnOneLine(Reason reason) {
        List<Executable> checks = new ArrayList<>();
        for (String payload : INJECTIONS) {
            checks.add(() -> {
                try (SpecLogCapture log = new SpecLogCapture()) {
                    StubExchange e = new StubExchange("POST", "/mcp/" + payload);
                    reason.apply(e);

                    reason.guard().doFilter(e.exchange, new CountingChain().chain);

                    verify(e.exchange).sendResponseHeaders(eq(reason.status), anyLong());
                    assertSingleCleanLine(guardRecords(log), payload);
                }
            });
        }
        assertAll(checks);
    }

    // Тот же сценарий на живом сервере: путь из строки запроса разбирает сам com.sun.net.httpserver.
    @Test
    void liveRejectionLogKeepsTheRequestPathOnOneLine() throws Exception {
        try (Fixture f = start(dir, false)) {
            List<Executable> checks = new ArrayList<>();
            for (String payload : INJECTIONS) {
                checks.add(() -> {
                    try (SpecLogCapture log = new SpecLogCapture()) {
                        RawResponse r = send(f.port, new RawRequest("POST", "/mcp/" + payload)
                                .header("Host: evil.example").json(PING));

                        assertEquals(403, r.status, payload + ": " + r);
                        assertSingleCleanLine(guardRecords(log), payload);
                    }
                });
            }
            assertAll(checks);
        }
    }

    // ==================== 7. HEAD: без тела и без объявленной длины ====================

    // Отказ на HEAD: sendResponseHeaders(код, -1) и ни байта тела — при любой причине отказа.
    @ParameterizedTest(name = "{0}")
    @EnumSource(Reason.class)
    void headRejectionDeclaresNoBodyAndWritesNone(Reason reason) throws Exception {
        StubExchange e = new StubExchange("HEAD", "/mcp");
        reason.apply(e);
        CountingChain chain = new CountingChain();

        reason.guard().doFilter(e.exchange, chain.chain);

        assertEquals(0, chain.handled.get());
        verify(e.exchange).sendResponseHeaders(reason.status, -1L);
        verify(e.exchange, never()).sendResponseHeaders(eq(reason.status), longThat(len -> len != -1L));
        assertEquals(0, e.body.size(), "a HEAD response must carry no body bytes");
        verify(e.exchange, atLeastOnce()).close();
    }

    // Страховка: на прочие методы отказ по-прежнему несёт тело JSON-RPC с объявленной длиной.
    @ParameterizedTest(name = "{0}")
    @EnumSource(Reason.class)
    void nonHeadRejectionStillCarriesTheJsonBody(Reason reason) throws Exception {
        for (String method : new String[] {"POST", "GET", "DELETE"}) {
            StubExchange e = new StubExchange(method, "/mcp");
            reason.apply(e);

            reason.guard().doFilter(e.exchange, new CountingChain().chain);

            String body = new String(e.body.toByteArray(), StandardCharsets.UTF_8);
            assertTrue(body.contains("\"jsonrpc\":\"2.0\""), method + " " + reason + ": " + body);
            verify(e.exchange).sendResponseHeaders(reason.status, (long) e.body.size());
        }
    }

    /** Записи журнала встроенного HTTP-сервера JDK (там он предупреждает о длине тела у HEAD). */
    private static final class JdkServerLog implements AutoCloseable {
        private final Logger logger = Logger.getLogger("com.sun.net.httpserver");
        private final Level previousLevel = logger.getLevel();
        final List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());
        private final Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };

        JdkServerLog() {
            handler.setLevel(Level.ALL);
            logger.addHandler(handler);
            logger.setLevel(Level.ALL);
        }

        List<String> headWarnings() {
            List<String> result = new ArrayList<>();
            synchronized (records) {
                for (LogRecord r : records) {
                    String message = String.valueOf(r.getMessage());
                    if (r.getLevel().intValue() >= Level.WARNING.intValue() && message.contains("HEAD")) {
                        result.add(message);
                    }
                }
            }
            return result;
        }

        @Override
        public void close() {
            logger.removeHandler(handler);
            logger.setLevel(previousLevel);
        }
    }

    // Живой сервер: отказ на HEAD (чужой Host — 403, без токена — 401) не передаёт серверу JDK длину тела —
    // тот не пишет предупреждение «content length for a HEAD request».
    @ParameterizedTest(name = "token={0}")
    @ValueSource(booleans = {false, true})
    void liveHeadRejectionPassesNoBodyLengthToTheServer(boolean requireToken) throws Exception {
        try (Fixture f = start(dir, requireToken); JdkServerLog jdk = new JdkServerLog()) {
            RawResponse foreign = send(f.port, new RawRequest("HEAD", "/mcp").header("Host: evil.example"));
            assertEquals(403, foreign.status, foreign.toString());
            if (requireToken) {
                RawResponse unauthorized = send(f.port, new RawRequest("HEAD", "/mcp").header("Host: " + f.hostHeader()));
                assertEquals(401, unauthorized.status, unauthorized.toString());
            }
            // запись предупреждения идёт в потоке сервера после отправки заголовков — даём ей завершиться
            Thread.sleep(200);
            assertEquals(Collections.emptyList(), jdk.headWarnings());
        }
    }

    // ==================== 5. Журнал: метод запроса, обратная косая, null ====================

    /** Методы с управляющими символами и разделителями строк; пробела нет — JDK режет метод по первому пробелу. */
    private static List<String> forgedMethods() {
        List<String> methods = new ArrayList<>();
        for (char c : SpecLogLines.INJECTED) {
            methods.add("GET" + c + "SEVERE:" + MARKER);
        }
        methods.add("GET\u001b[2K\nSEVERE:\t" + MARKER + "\u0085");
        return methods;
    }

    // Метод запроса тоже пишется в журнал: управляющие символы в нём не начинают новую запись и не управляют
    // терминалом, а сам метод восстанавливается из записи — при любой причине отказа.
    @ParameterizedTest(name = "{0}")
    @EnumSource(Reason.class)
    void rejectionLogKeepsTheMethodOnOneLine(Reason reason) {
        List<Executable> checks = new ArrayList<>();
        for (String method : forgedMethods()) {
            checks.add(() -> {
                try (SpecLogCapture log = new SpecLogCapture()) {
                    StubExchange e = new StubExchange(method, "/mcp");
                    reason.apply(e);

                    reason.guard().doFilter(e.exchange, new CountingChain().chain);

                    verify(e.exchange).sendResponseHeaders(eq(reason.status), anyLong());
                    SpecLogLines.assertLoggedOnOneLine(guardRecords(log), method);
                }
            });
        }
        assertAll(checks);
    }

    /**
     * Методы для живого сервера: строка запроса читается побайтно (ISO-8859-1), поэтому U+2028 приходит байтами
     * UTF-8 — тремя символами, среди которых управляющий U+0080.
     */
    private static List<String> liveForgedMethods() {
        List<String> methods = new ArrayList<>();
        for (String method : forgedMethods()) {
            if (method.indexOf(' ') < 0 && method.indexOf(' ') < 0) {
                methods.add(method);
            }
        }
        methods.add("GETâ\u0080¨SEVERE:" + MARKER);
        return methods;
    }

    private static final String[] JDK_METHOD_DIAGNOSTICS = {
        "Bad request line", "Invalid CR in request header", "Invalid character in request header"
    };

    private static void assertLiveGuardControl(Fixture f) throws Exception {
        try (SpecLogCapture log = new SpecLogCapture()) {
            RawResponse r = send(f.port, new RawRequest("POST", "/mcp").header("Host: evil.example"));
            assertEquals(403, r.status, r.toString());
            SpecLogLines.assertLoggedOnOneLine(guardRecords(log), "POST");
        }
    }

    // Некоторые версии JDK отклоняют управляющие символы при разборе строки запроса.
    // Для каждого метода, дошедшего до фильтра, проверяем запись об отказе по Host.
    @Test
    void liveRejectionLogKeepsTheMethodOnOneLine() throws Exception {
        try (Fixture f = start(dir, false)) {
            List<Executable> checks = new ArrayList<>();
            checks.add(() -> assertLiveGuardControl(f));
            for (String method : liveForgedMethods()) {
                checks.add(() -> {
                    try (SpecLogCapture log = new SpecLogCapture()) {
                        RawResponse r = send(f.port, new RawRequest(method, "/mcp").header("Host: evil.example"));

                        if (!JdkHttpRejection.check(r, log, method, JDK_METHOD_DIAGNOSTICS)) {
                            assertEquals(403, r.status, SpecLogLines.visible(method) + ": " + r);
                            SpecLogLines.assertLoggedOnOneLine(guardRecords(log), method);
                        }
                    }
                });
            }
            assertAll(checks);
        }
    }

    /**
     * Пары «буквальный текст экранирования — настоящий символ»: обратная косая экранирована, поэтому записи
     * различимы при любой её форме. Обе записи шестнадцатеричных цифр (A и a) — чтобы различие не держалось
     * только на регистре.
     */
    private static final String[][] LOOKALIKES = {
        {"GET\\u000A" + MARKER, "GET\n" + MARKER},
        {"GET\\u000a" + MARKER, "GET\n" + MARKER},
        {"GET\\u001B" + MARKER, "GET\u001b" + MARKER},
        {"GET\\u001b" + MARKER, "GET\u001b" + MARKER},
        {"GET\\u0085" + MARKER, "GET\u0085" + MARKER},
        {"GET\\\\u000A" + MARKER, "GET\\\n" + MARKER},
    };

    private static String guardRecordFor(String method) throws Exception {
        try (SpecLogCapture log = new SpecLogCapture()) {
            StubExchange e = new StubExchange(method, "/mcp");
            Reason.HOST.apply(e);
            Reason.HOST.guard().doFilter(e.exchange, new CountingChain().chain);
            List<String> records = guardRecords(log);
            assertEquals(1, records.size(), "one record per refusal: " + SpecLogLines.visible(records));
            return records.get(0);
        }
    }

    // Обратимость: буквальная подстрока экранирования в методе и настоящий управляющий символ дают разные
    // записи, и обе — одной строкой.
    @Test
    void literalEscapeTextAndARealControlCharacterGiveDifferentRecords() {
        List<Executable> checks = new ArrayList<>();
        for (String[] pair : LOOKALIKES) {
            checks.add(() -> {
                String literal = guardRecordFor(pair[0]);
                String real = guardRecordFor(pair[1]);

                SpecLogLines.assertNoLineBreak(literal, SpecLogLines.visible(pair[0]));
                SpecLogLines.assertNoLineBreak(real, SpecLogLines.visible(pair[1]));
                assertNotEquals(literal, real, "indistinguishable records for " + SpecLogLines.visible(pair[0])
                        + " and " + SpecLogLines.visible(pair[1]));
            });
        }
        assertAll(checks);
    }

    /** Узнаёт форму экранирования одной обратной косой из прямой записи с известными границами. */
    private static String escapedBackslash() throws Exception {
        String record = guardRecordFor("GET\\" + MARKER);
        String prefix = " GET";
        int start = record.indexOf(prefix);
        int end = record.lastIndexOf(MARKER + " ");
        assertTrue(start >= 0 && end > start + prefix.length(), "the probe must log one escaped backslash: "
                + SpecLogLines.visible(record));
        String escaped = record.substring(start + prefix.length(), end);
        assertNotEquals("\\", escaped, "the probe must escape a backslash");
        SpecLogLines.assertNoLineBreak(escaped, "escaped backslash");
        return escaped;
    }

    private static void assertFullMethodLogged(String record, String method, String escapedBackslash) {
        String context = SpecLogLines.visible(method);
        SpecLogLines.assertNoLineBreak(record, context);
        StringBuilder expected = new StringBuilder(" ");
        for (char c : method.toCharArray()) {
            if (c == '\\') {
                expected.append(Pattern.quote(escapedBackslash));
            } else if (SpecLogLines.breaksLine(c)) {
                expected.append("\\\\u(?i:").append(String.format("%04x", (int) c)).append(')');
            } else {
                expected.append(Pattern.quote(String.valueOf(c)));
            }
        }
        expected.append(' ');
        assertTrue(Pattern.compile(expected.toString()).matcher(record).find(),
                "the full method must reach the log: " + context + " in " + SpecLogLines.visible(record));
    }

    // Каждую дошедшую до фильтра сторону проверяем отдельно. Прямой тест различимости покрывает все пары.
    @Test
    void liveLiteralEscapeTextAndARealControlCharacterGiveDifferentRecords() throws Exception {
        String escapedBackslash = escapedBackslash();
        try (Fixture f = start(dir, false)) {
            List<Executable> checks = new ArrayList<>();
            checks.add(() -> assertLiveGuardControl(f));
            for (String[] pair : LOOKALIKES) {
                checks.add(() -> {
                    String[] records = new String[2];
                    for (int i = 0; i < 2; i++) {
                        try (SpecLogCapture log = new SpecLogCapture()) {
                            RawResponse r = send(f.port, new RawRequest(pair[i], "/mcp").header("Host: evil.example"));
                            if (JdkHttpRejection.check(r, log, pair[i], JDK_METHOD_DIAGNOSTICS)) {
                                continue;
                            }
                            assertEquals(403, r.status, SpecLogLines.visible(pair[i]) + ": " + r);
                            List<String> found = guardRecords(log);
                            assertEquals(1, found.size(), "one record per refusal: " + SpecLogLines.visible(found));
                            assertFullMethodLogged(found.get(0), pair[i], escapedBackslash);
                            records[i] = found.get(0);
                        }
                    }
                    if (records[0] != null && records[1] != null) {
                        assertNotEquals(records[0], records[1], "indistinguishable records for "
                                + SpecLogLines.visible(pair[0]) + " and " + SpecLogLines.visible(pair[1]));
                    }
                });
            }
            assertAll(checks);
        }
    }

    // null в методе или в пути (у непрозрачного URI сырого пути нет) не роняет фильтр: отказ уходит как обычно,
    // запись в журнале есть и она одной строкой.
    @Test
    void nullMethodOrPathDoesNotBreakTheRefusal() {
        URI opaque = URI.create("urn:sh3d:mcp");
        assertNull(opaque.getRawPath(), "precondition: an opaque URI has no raw path");
        String[][] cases = {{null, "/mcp"}, {"POST", null}, {null, null}};
        List<Executable> checks = new ArrayList<>();
        for (String[] c : cases) {
            checks.add(() -> {
                try (SpecLogCapture log = new SpecLogCapture()) {
                    StubExchange e = new StubExchange(c[0], "/mcp").header("Host", "evil.example:" + PORT);
                    if (c[1] == null) {
                        when(e.exchange.getRequestURI()).thenReturn(opaque);
                    }
                    CountingChain chain = new CountingChain();

                    assertDoesNotThrow(() -> new RequestGuard(PORT, null).doFilter(e.exchange, chain.chain),
                            "method=" + c[0] + " path=" + c[1]);

                    assertEquals(0, chain.handled.get());
                    verify(e.exchange).sendResponseHeaders(eq(403), anyLong());
                    List<String> records = guardRecords(log);
                    assertFalse(records.isEmpty(), "the refusal must be logged: method=" + c[0] + " path=" + c[1]);
                    for (String record : records) {
                        SpecLogLines.assertNoLineBreak(record, "method=" + c[0] + " path=" + c[1]);
                    }
                }
            });
        }
        assertAll(checks);
    }

    // Страховка: в журнал идёт сырой путь — разные некорректные байты (%FF и %FE) дают различимые записи.
    @Test
    void liveRejectionLogKeepsDifferentPathBytesDistinguishable() throws Exception {
        try (Fixture f = start(dir, false)) {
            String[] paths = {"/mcp/%FFX", "/mcp/%FEX"};
            String[] records = new String[paths.length];
            for (int i = 0; i < paths.length; i++) {
                try (SpecLogCapture log = new SpecLogCapture()) {
                    RawResponse r = send(f.port, new RawRequest("POST", paths[i]).header("Host: evil.example").json(PING));
                    assertEquals(403, r.status, paths[i] + ": " + r);
                    List<String> found = guardRecords(log);
                    assertEquals(1, found.size(), paths[i] + ": " + found);
                    records[i] = found.get(0);
                }
            }
            assertNotEquals(records[0], records[1], "different path bytes must give different records");
        }
    }
}
