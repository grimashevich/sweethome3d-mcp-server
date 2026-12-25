package com.sh3d.mcp.http;

import com.sh3d.mcp.http.SpecHttpSupport.Fixture;
import com.sh3d.mcp.http.SpecHttpSupport.RawResponse;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static com.sh3d.mcp.http.SpecHttpSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Соединение keep-alive после ответов сервера (issue #16). Клиент с пулом соединений, прочитав ответ целиком,
 * отправляет следующий запрос по тому же TCP-соединению и должен получить на него нормальный ответ — после любого
 * ответа сервера: без тела ({@code sendResponseHeaders(код, -1)}) и с телом, на запрос без тела и с непрочитанным
 * телом до 4 КиБ. Сами ответы при этом прежние: статус, отсутствие тела, нет {@code Connection: close}.
 * <p>
 * Встроенный {@code com.sun.net.httpserver} на Java 8 и 11 закрывает соединение после ответа без тела, если поток
 * тела запроса никто не прочитал, и не шлёт {@code Connection: close}. На JDK 21 сервер и так держит соединение.
 * Поэтому без исправления случаи «без тела» (кроме {@code notifications/initialized}: его тело сервер читает сам)
 * краснеют на JDK 11 — в CI это прогон юнит-тестов на JDK 11, — а на 21 зелёные и без него; Java 8 с тем же
 * поведением проверяет живой тест {@code KeepAliveLiveIT}. Исход не зависит от времени: старый сервер решает
 * закрыть соединение, ещё не прочитав следующий запрос, поэтому тот не обслуживается ни в одном прогоне. Что проба
 * действительно замечает закрытие, а не проглатывает его, проверяет раздел «Самопроверка пробы».
 * <p>
 * Отказ 413 (тело больше предела) здесь не проверяется: судьба соединения после него не задана.
 * <p>
 * Два сервера на весь класс — без токена и с токеном: каждый случай открывает своё соединение и свою сессию, а
 * остановка сервера стоит секунду.
 */
class KeepAliveSpecTest {

    private static final String UNKNOWN_SESSION = "00000000-0000-0000-0000-000000000000";
    private static final String INITIALIZED = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
    /** Следующий запрос по тому же соединению; свой id отличает его ответ от ответа на первый запрос. */
    private static final String NEXT_PING = "{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"ping\"}";
    /** Тело ровно 4 КиБ — верхняя граница, при которой соединение обязано остаться пригодным. */
    private static final byte[] BODY_4K = filled(4096);

    @TempDir
    static Path dir;

    /** Сервер без токена. */
    private static Ctx open;
    /** Сервер, требующий токен. */
    private static Ctx guarded;

    @BeforeAll
    static void startServers() throws Exception {
        open = new Ctx(Files.createDirectories(dir.resolve("open")), false);
        guarded = new Ctx(Files.createDirectories(dir.resolve("guarded")), true);
    }

    @AfterAll
    static void stopServers() {
        for (Ctx ctx : new Ctx[] {open, guarded}) {
            if (ctx != null) {
                ctx.close();
            }
        }
    }

    private static Ctx server(boolean requireToken) {
        return requireToken ? guarded : open;
    }

    // ==================== Случаи ====================

    /**
     * Первый запрос по соединению и ожидаемый ответ на него. Случаи «без тела» — все места, где сервер отвечает
     * без тела; контрольные «с телом» держат соединение и на старом сервере.
     */
    private enum Case {
        // ---- ответ без тела ----
        GET_MCP_SSE("GET /mcp (SSE stream) -> 405", 405, true, false) {
            @Override
            Req request(Ctx c) throws IOException {
                return c.mcp("GET").header("Accept: text/event-stream").header("Mcp-Session-Id: " + c.newSession());
            }
        },
        DELETE_UNKNOWN_SESSION("DELETE /mcp, unknown session -> 200", 200, true, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("DELETE").header("Mcp-Session-Id: " + UNKNOWN_SESSION);
            }
        },
        DELETE_WITHOUT_SESSION("DELETE /mcp, no session header -> 200", 200, true, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("DELETE");
            }
        },
        DELETE_WITH_4K_BODY("DELETE /mcp, unknown session, 4 KiB body -> 200", 200, true, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("DELETE").header("Mcp-Session-Id: " + UNKNOWN_SESSION)
                        .body(BODY_4K, "application/octet-stream");
            }
        },
        // Тело уведомления сервер читает сам, поэтому этот случай держит соединение и без исправления
        INITIALIZED_NOTIFICATION("POST /mcp notifications/initialized -> 202", 202, true, false) {
            @Override
            Req request(Ctx c) throws IOException {
                return c.mcp("POST").header("Mcp-Session-Id: " + c.newSession()).json(INITIALIZED);
            }
        },
        HEAD_MCP("HEAD /mcp -> 405", 405, true, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("HEAD");
            }
        },
        HEAD_HEALTH("HEAD /health -> 405", 405, true, false) {
            @Override
            Req request(Ctx c) {
                return c.at("HEAD", "/health");
            }
        },
        POST_HEALTH_SMALL_BODY("POST /health, small body -> 405", 405, true, false) {
            @Override
            Req request(Ctx c) {
                return c.at("POST", "/health").json("{}");
            }
        },
        POST_HEALTH_4K_BODY("POST /health, 4 KiB body -> 405", 405, true, false) {
            @Override
            Req request(Ctx c) {
                return c.at("POST", "/health").body(BODY_4K, "application/octet-stream");
            }
        },
        POST_HEALTH_CHUNKED_BODY("POST /health, chunked body -> 405", 405, true, false) {
            @Override
            Req request(Ctx c) {
                return c.at("POST", "/health").json("{\"status\":\"?\"}").chunked();
            }
        },
        HEAD_FOREIGN_HOST("HEAD /mcp, foreign Host -> 403", 403, true, false) {
            @Override
            Req request(Ctx c) {
                return new Req("HEAD", "/mcp").header("Host: evil.example");
            }
        },
        HEAD_FOREIGN_ORIGIN("HEAD /mcp, foreign Origin -> 403", 403, true, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("HEAD").header("Origin: http://evil.example");
            }
        },
        HEAD_WITHOUT_TOKEN("HEAD /mcp, token required, none sent -> 401", 401, true, true) {
            @Override
            Req request(Ctx c) {
                return new Req("HEAD", "/mcp").header("Host: " + c.f.hostHeader());
            }
        },

        // ---- контроль: ответ с телом ----
        GET_HEALTH("GET /health -> 200 (control, with body)", 200, false, false) {
            @Override
            Req request(Ctx c) {
                return c.at("GET", "/health");
            }
        },
        POST_PING("POST /mcp ping -> 200 (control, with body)", 200, false, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("POST").json(PING);
            }
        },
        POST_FOREIGN_HOST("POST /mcp, foreign Host, body unread -> 403 (control, with body)", 403, false, false) {
            @Override
            Req request(Ctx c) {
                return new Req("POST", "/mcp").header("Host: evil.example").json(PING);
            }
        },
        POST_FOREIGN_ORIGIN("POST /mcp, foreign Origin, body unread -> 403 (control, with body)", 403, false, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("POST").header("Origin: http://evil.example").json(PING);
            }
        },
        POST_WITHOUT_TOKEN("POST /mcp, token required, none sent, body unread -> 401 (control, with body)",
                401, false, true) {
            @Override
            Req request(Ctx c) {
                return new Req("POST", "/mcp").header("Host: " + c.f.hostHeader()).json(PING);
            }
        };

        private final String label;
        final int status;
        final boolean bodiless;
        final boolean requireToken;

        Case(String label, int status, boolean bodiless, boolean requireToken) {
            this.label = label;
            this.status = status;
            this.bodiless = bodiless;
            this.requireToken = requireToken;
        }

        abstract Req request(Ctx c) throws IOException;

        @Override
        public String toString() {
            return label;
        }
    }

    // ==================== 1. Следующий запрос по тому же соединению ====================

    // Ответ прочитан целиком — следующий запрос по тому же сокету получает нормальный ответ. Сам первый ответ
    // прежний: статус, тело (нет или есть), нет Connection: close.
    @ParameterizedTest(name = "{0}")
    @EnumSource(Case.class)
    void nextRequestOnTheSameConnectionIsServed(Case c) throws Exception {
        Ctx ctx = server(c.requireToken);
        try (Conn conn = new Conn(ctx.f.port)) {
            Req request = c.request(ctx);
            RawResponse first = conn.exchange(request);

            assertEquals(c.status, first.status, c + ": " + first);
            assertNoConnectionClose(c.toString(), first);
            if (c.bodiless) {
                assertBodiless(c.toString(), request, first);
            } else {
                assertFalse(first.body.isEmpty(), c + ": the response must keep its body: " + first);
            }

            assertNextRequestServed(conn, ctx.ping(), c.toString());
        }
    }

    // DELETE своей сессии: ответ прежний (200 без тела), сессия по-прежнему удаляется, соединение пригодно.
    // Удаление видно снаружи так: следующий вызов по этому идентификатору сервер обслуживает, восстановив
    // сессию, и предупреждает об этом (поведение известного истёкшего идентификатора).
    @Test
    void deleteOfOwnSessionStillRemovesItAndKeepsTheConnection() throws Exception {
        Ctx ctx = server(false);
        try (Conn conn = new Conn(ctx.f.port)) {
            String session = ctx.newSession();
            assertFalse(callRecorder(ctx, session).contains("auto-recreated"),
                    "a live session must not be reported as recreated");

            Req delete = ctx.mcp("DELETE").header("Mcp-Session-Id: " + session);
            RawResponse deleted = conn.exchange(delete);
            assertEquals(200, deleted.status, deleted.toString());
            assertNoConnectionClose("DELETE /mcp, own session", deleted);
            assertBodiless("DELETE /mcp, own session", delete, deleted);
            assertTrue(callRecorder(ctx, session).contains("auto-recreated"),
                    "DELETE /mcp must still remove the session");

            assertNextRequestServed(conn, ctx.ping(), "DELETE /mcp, own session");
        }
    }

    // Порядок, в котором ходит клиент MCP (issue #16): initialize, notifications/initialized, GET /mcp (SSE),
    // tools/list, DELETE, ping — всё по одному соединению.
    @Test
    void clientHandshakeSequenceRunsOnOneConnection() throws Exception {
        Ctx ctx = server(false);
        try (Conn conn = new Conn(ctx.f.port)) {
            RawResponse init = conn.exchange(ctx.mcp("POST").json(INITIALIZE));
            assertEquals(200, init.status, init.toString());
            String session = init.header("Mcp-Session-Id");
            assertNotNull(session, "initialize must return Mcp-Session-Id");

            String[] steps = {"notifications/initialized", "GET /mcp (SSE stream)", "tools/list", "DELETE /mcp"};
            Req[] requests = {
                ctx.mcp("POST").header("Mcp-Session-Id: " + session).json(INITIALIZED),
                ctx.mcp("GET").header("Accept: text/event-stream").header("Mcp-Session-Id: " + session),
                ctx.mcp("POST").header("Mcp-Session-Id: " + session)
                        .json("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"),
                ctx.mcp("DELETE").header("Mcp-Session-Id: " + session),
            };
            int[] statuses = {202, 405, 200, 200};
            String previous = "initialize";
            for (int i = 0; i < steps.length; i++) {
                RawResponse response = exchangeOnLiveConnection(conn, requests[i], previous);
                assertEquals(statuses[i], response.status, steps[i] + ": " + response);
                previous = steps[i];
            }
            assertNextRequestServed(conn, ctx.ping(), previous);
        }
    }

    // ==================== 2. Отказ не ждёт тела запроса ====================

    // Проверки Host, Origin и токена идут до любого чтения тела: отказ приходит, пока клиент ещё не отправил
    // объявленное тело. Дочитывание тела перед ответом без тела не переезжает ни раньше проверок, ни к ответам с телом.
    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Case.class, names = {"POST_FOREIGN_HOST", "POST_FOREIGN_ORIGIN", "POST_WITHOUT_TOKEN"})
    void rejectionDoesNotWaitForTheRequestBody(Case c) throws Exception {
        Ctx ctx = server(c.requireToken);
        assertRejectedWithoutWaitingForTheBody(ctx, c.request(ctx).withholdBody(), c.status, c.toString());
    }

    /** Причина отказа {@link RequestGuard} для HEAD-запроса, объявившего тело. */
    private enum HeadRejection {
        FOREIGN_HOST("foreign Host -> 403", 403, false) {
            @Override
            Req request(Ctx c) {
                return new Req("HEAD", "/mcp").header("Host: evil.example");
            }
        },
        FOREIGN_ORIGIN("foreign Origin -> 403", 403, false) {
            @Override
            Req request(Ctx c) {
                return c.mcp("HEAD").header("Origin: http://evil.example");
            }
        },
        WITHOUT_TOKEN("token required, none sent -> 401", 401, true) {
            @Override
            Req request(Ctx c) {
                return new Req("HEAD", "/mcp").header("Host: " + c.f.hostHeader());
            }
        };

        private final String label;
        final int status;
        final boolean requireToken;

        HeadRejection(String label, int status, boolean requireToken) {
            this.label = label;
            this.status = status;
            this.requireToken = requireToken;
        }

        abstract Req request(Ctx c);

        @Override
        public String toString() {
            return label;
        }
    }

    // То же для отказа без тела: HEAD объявил тело (Content-Length: 4096), но не прислал его. Дочитывать перед
    // отказом можно только запрос без объявленного тела, поэтому ответ приходит сразу. Соединение после такого
    // отказа может закрыться — оно здесь не проверяется.
    @ParameterizedTest(name = "HEAD /mcp, {0}")
    @EnumSource(HeadRejection.class)
    void headRejectionDoesNotWaitForTheDeclaredBody(HeadRejection r) throws Exception {
        Ctx ctx = server(r.requireToken);
        Req request = r.request(ctx).body(BODY_4K, "application/octet-stream").withholdBody();
        assertRejectedWithoutWaitingForTheBody(ctx, request, r.status, "HEAD /mcp, " + r);
    }

    /** Отказ приходит за 5 с, хотя объявленное тело запроса не отправлено. */
    private static void assertRejectedWithoutWaitingForTheBody(Ctx ctx, Req request, int status, String what)
            throws IOException {
        try (Conn conn = new Conn(ctx.f.port)) {
            conn.socket.setSoTimeout(5_000);
            RawResponse response;
            try {
                response = conn.exchange(request);
            } catch (SocketTimeoutException e) {
                throw new AssertionError(what + ": the rejection waited for the request body", e);
            }
            assertEquals(status, response.status, what + ": " + response);
        }
    }

    // ==================== 3. Самопроверка пробы ====================

    // Проба не проглатывает обрыв: заглушка отвечает без тела и закрывает соединение, как сервер JDK 8/11 в
    // issue #16, — проверка следующего запроса обязана упасть. Оба вида обрыва: заглушка закрыла соединение до
    // следующего запроса (клиент видит конец потока) или закрыла, не прочитав его (клиент видит сброс).
    @ParameterizedTest(name = "stub closes {0}")
    @ValueSource(strings = {"before the next request", "with the next request unread"})
    void probeFailsWhenTheServerDropsTheConnection(String when) throws Exception {
        boolean unread = when.startsWith("with");
        try (ClosingStub stub = new ClosingStub(unread); Conn conn = new Conn(stub.port())) {
            RawResponse first = conn.exchange(new Req("GET", "/mcp").header("Host: 127.0.0.1:" + stub.port()));
            assertEquals(405, first.status, first.toString());
            if (!unread) {
                stub.awaitClosed();
            }

            Req next = new Req("POST", "/mcp").header("Host: 127.0.0.1:" + stub.port()).json(NEXT_PING);
            AssertionError error = assertThrows(AssertionError.class,
                    () -> assertNextRequestServed(conn, next, "stub 405"));
            assertTrue(error.getMessage().contains("closed the keep-alive connection"), error.getMessage());
            stub.assertNoFailure();
        }
    }

    // ==================== Проверки ====================

    /**
     * Следующий запрос по тому же соединению получает нормальный ответ: на {@code ping} с id 99 — 200 и пустой
     * {@code result} с тем же id. Обрыв, сброс, конец потока и тайм-аут — падение с указанием issue #16.
     */
    private static void assertNextRequestServed(Conn conn, Req next, String after) {
        RawResponse response = exchangeOnLiveConnection(conn, next, after);
        assertEquals(200, response.status, "the request after '" + after + "': " + response);
        assertTrue(response.body.contains("\"id\":99") && response.body.contains("\"result\":{}"),
                "the request after '" + after + "' must get its own ping result: " + response.body);
    }

    private static RawResponse exchangeOnLiveConnection(Conn conn, Req next, String after) {
        try {
            return conn.exchange(next);
        } catch (IOException e) {
            throw new AssertionError("issue #16: after '" + after + "' the server closed the keep-alive connection "
                    + "instead of answering the next request on it: " + e, e);
        }
    }

    /** Ответ без тела: тела нет; на не-HEAD длина объявлена нулевой, а не потоком до закрытия соединения. */
    private static void assertBodiless(String what, Req request, RawResponse response) {
        assertEquals("", response.body, what + ": the response must stay without a body");
        if (!request.isHead()) {
            assertEquals("0", response.header("Content-Length"), what + ": " + describe(response));
        }
    }

    private static void assertNoConnectionClose(String what, RawResponse response) {
        for (String value : response.headerValues("Connection")) {
            assertFalse(value.toLowerCase(Locale.ROOT).contains("close"),
                    what + ": the response must not add 'Connection: close' — " + describe(response));
        }
    }

    /** Вызов инструмента-счётчика по отдельному соединению; возвращает тело ответа. */
    private static String callRecorder(Ctx ctx, String session) throws IOException {
        RawResponse response = send(ctx.f.port, post(ctx.f.hostHeader(), CALL_RECORDER)
                .header("Mcp-Session-Id: " + session));
        assertEquals(200, response.status, response.toString());
        assertTrue(response.body.contains("executed"), response.body);
        return response.body;
    }

    /** Строка состояния и все заголовки ответа. */
    private static String describe(RawResponse response) {
        StringBuilder sb = new StringBuilder(response.statusLine);
        for (String[] h : response.headers) {
            sb.append(" | ").append(h[0]).append(": ").append(h[1]);
        }
        return sb.toString();
    }

    private static byte[] filled(int size) {
        byte[] body = new byte[size];
        Arrays.fill(body, (byte) 'x');
        return body;
    }

    // ==================== Сервер и соединение ====================

    /** Запущенный сервер и его токен, если сервер его требует. */
    private static final class Ctx implements AutoCloseable {
        final Fixture f;
        final String token;

        Ctx(Path dir, boolean requireToken) throws Exception {
            f = start(dir, requireToken);
            token = requireToken ? f.tokenFromFile() : null;
        }

        /** Запрос с верным Host и, если сервер требует, с токеном. */
        Req at(String method, String path) {
            Req r = new Req(method, path).header("Host: " + f.hostHeader());
            if (token != null) {
                r.header(bearer(token));
            }
            return r;
        }

        Req mcp(String method) {
            Req r = at(method, "/mcp");
            if ("POST".equals(method)) {
                r.header("Accept: application/json, text/event-stream");
            }
            return r;
        }

        Req ping() {
            return mcp("POST").json(NEXT_PING);
        }

        /** Новая сессия, открытая по отдельному соединению. */
        String newSession() throws IOException {
            return openSession(f, token);
        }

        @Override
        public void close() {
            f.close();
        }
    }

    /**
     * HTTP/1.1-запрос без {@code Connection: close}: соединение по умолчанию остаётся открытым, как у клиента с
     * пулом. Тело — с {@code Content-Length} или кусками ({@code Transfer-Encoding: chunked}).
     */
    private static final class Req {
        private final String method;
        private final String path;
        private final List<String> headerLines = new ArrayList<>();
        private byte[] body;
        private String contentType;
        private boolean chunked;
        private boolean withholdBody;

        Req(String method, String path) {
            this.method = method;
            this.path = path;
        }

        Req header(String line) {
            headerLines.add(line);
            return this;
        }

        Req json(String json) {
            return body(json.getBytes(StandardCharsets.UTF_8), "application/json");
        }

        Req body(byte[] bytes, String type) {
            this.body = bytes;
            this.contentType = type;
            return this;
        }

        Req chunked() {
            this.chunked = true;
            return this;
        }

        /** Объявить тело в заголовках, но не отправлять его. */
        Req withholdBody() {
            this.withholdBody = true;
            return this;
        }

        boolean isHead() {
            return "HEAD".equals(method);
        }

        byte[] bytes() {
            StringBuilder head = new StringBuilder();
            head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            for (String h : headerLines) {
                head.append(h).append("\r\n");
            }
            if (body != null) {
                head.append("Content-Type: ").append(contentType).append("\r\n");
                head.append(chunked ? "Transfer-Encoding: chunked" : "Content-Length: " + body.length).append("\r\n");
            }
            head.append("\r\n");
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] headBytes = head.toString().getBytes(StandardCharsets.ISO_8859_1);
            all.write(headBytes, 0, headBytes.length);
            if (body != null && !withholdBody) {
                if (chunked) {
                    byte[] size = (Integer.toHexString(body.length) + "\r\n").getBytes(StandardCharsets.US_ASCII);
                    all.write(size, 0, size.length);
                    all.write(body, 0, body.length);
                    byte[] end = "\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
                    all.write(end, 0, end.length);
                } else {
                    all.write(body, 0, body.length);
                }
            }
            return all.toByteArray();
        }
    }

    /** Одно TCP-соединение: запросы идут по нему друг за другом, ответ каждого читается целиком. */
    private static final class Conn implements AutoCloseable {
        final Socket socket;
        private final InputStream in;
        private final OutputStream out;

        Conn(int port) throws IOException {
            socket = new Socket("127.0.0.1", port);
            socket.setSoTimeout(15_000);
            in = socket.getInputStream();
            out = socket.getOutputStream();
        }

        RawResponse exchange(Req request) throws IOException {
            out.write(request.bytes());
            out.flush();
            return read(in, request.isHead());
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /**
     * Читает один ответ ровно до его конца: по {@code Content-Length} или кускам. Ответ без объявленной длины
     * заканчивается только закрытием соединения — это падение, а не чтение до конца потока.
     */
    private static RawResponse read(InputStream in, boolean head) throws IOException {
        String statusLine = readLine(in);
        String[] parts = statusLine.split(" ", 3);
        int status = Integer.parseInt(parts[1]);
        List<String[]> headers = new ArrayList<>();
        String line;
        while (!(line = readLine(in)).isEmpty()) {
            int colon = line.indexOf(':');
            headers.add(new String[] {line.substring(0, colon).trim(), line.substring(colon + 1).trim()});
        }
        RawResponse partial = new RawResponse(status, statusLine, headers, "");
        if (head || status == 204 || status == 304) {
            return partial;
        }
        String te = partial.header("Transfer-Encoding");
        String cl = partial.header("Content-Length");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            int size;
            while ((size = Integer.parseInt(readLine(in).split(";", 2)[0].trim(), 16)) > 0) {
                body.write(readExactly(in, size), 0, size);
                readLine(in);
            }
            readLine(in);
        } else if (cl != null) {
            int length = Integer.parseInt(cl.trim());
            body.write(readExactly(in, length), 0, length);
        } else {
            fail("the response declares no length, so it ends only when the connection closes: " + partial);
        }
        return new RawResponse(status, statusLine, headers, new String(body.toByteArray(), StandardCharsets.UTF_8));
    }

    /** Строка до CRLF; конец потока до неё — {@link EOFException}. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != '\n') {
            if (b == -1) {
                throw new EOFException("the server closed the connection"
                        + (line.size() == 0 ? "" : " in the middle of a line"));
            }
            if (b != '\r') {
                line.write(b);
            }
        }
        return new String(line.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(data, off, length - off);
            if (n < 0) {
                throw new EOFException("the server closed the connection after " + off + " of " + length + " bytes");
            }
            off += n;
        }
        return data;
    }

    /**
     * Заглушка для самопроверки: отвечает на первый запрос 405 без тела и закрывает соединение. С
     * {@code waitForNextRequest} сначала дожидается следующего запроса и закрывает, не читая его.
     */
    private static final class ClosingStub implements AutoCloseable {
        private final ServerSocket server;
        private final Thread thread;
        private volatile Throwable failure;

        ClosingStub(boolean waitForNextRequest) throws IOException {
            server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> serve(waitForNextRequest), "keepalive-closing-stub");
            thread.setDaemon(true);
            thread.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void serve(boolean waitForNextRequest) {
            try (Socket socket = server.accept()) {
                InputStream in = socket.getInputStream();
                while (!readLine(in).isEmpty()) {
                    // заголовки первого запроса; тела у него нет
                }
                OutputStream out = socket.getOutputStream();
                out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-length: 0\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                if (waitForNextRequest) {
                    long deadline = System.nanoTime() + 10_000_000_000L;
                    while (in.available() == 0 && System.nanoTime() < deadline) {
                        Thread.sleep(5);
                    }
                    assertTrue(in.available() > 0, "the next request did not arrive at the stub");
                }
            } catch (Throwable t) {
                failure = t;
            }
        }

        void awaitClosed() throws InterruptedException {
            thread.join(10_000);
            assertFalse(thread.isAlive(), "the stub did not close the connection");
        }

        void assertNoFailure() {
            if (failure != null) {
                throw new AssertionError("the stub failed: " + failure, failure);
            }
        }

        @Override
        public void close() throws Exception {
            server.close();
            thread.join(10_000);
        }
    }
}
