package com.sh3d.mcp.e2e;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Соединение keep-alive живого сервера (issue #16). Клиент MCP с пулом соединений после рукопожатия открывает
 * необязательный поток SSE ({@code GET /mcp}; сервер его не поддерживает и отвечает 405 без тела) и сразу
 * запрашивает {@code tools/list} — по тому же TCP-соединению. Сервер обязан на него ответить, а не закрыть
 * соединение молча.
 * <p>
 * Встроенный HTTP-сервер Java 8 и 11 закрывает соединение после ответа без тела, если тело запроса не прочитано, и
 * не шлёт {@code Connection: close}; на Java 21 — нет. Поэтому без исправления эти тесты краснеют, когда Sweet Home
 * 3D работает на Java 8 или 11 (в CI — прогоны e2e на Java 8 и 11), и зелёные на 21. Запросы идут по сырому сокету:
 * клиентские библиотеки Java сами переподключаются и прячут закрытое соединение.
 */
class KeepAliveLiveIT extends LiveTestBase {

    private static final String TOOLS_LIST = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}";

    @Test
    void toolsListIsServedOnTheConnectionThatAskedForTheSseStream() throws IOException {
        try (Connection c = new Connection()) {
            String session = c.handshake();
            try {
                Reply sse = c.send("GET", session, null, "Accept: text/event-stream");
                assertEquals(405, sse.status, "GET /mcp: the server has no SSE stream — " + sse);
                assertBodilessWithoutConnectionClose("GET /mcp", sse);

                assertToolsListServed(c, session, "GET /mcp (SSE stream)");
            } finally {
                deleteQuietly(session);
            }
        }
    }

    @Test
    void toolsListIsServedOnTheConnectionThatDeletedAnotherSession() throws IOException {
        McpLiveClient other = new McpLiveClient(endpoint(), bearerToken());
        try {
            other.initialize();
            assertDeleteKeepsTheConnection(other.sessionId(), "DELETE /mcp of another client's session");
        } finally {
            other.close();
        }
    }

    @Test
    void toolsListIsServedOnTheConnectionThatDeletedAnUnknownSession() throws IOException {
        assertDeleteKeepsTheConnection(UUID.randomUUID().toString(), "DELETE /mcp of an unknown session");
    }

    /** Рукопожатие по соединению, DELETE чужой сессии по нему же, затем {@code tools/list} своей сессии. */
    private void assertDeleteKeepsTheConnection(String sessionToDelete, String what) throws IOException {
        try (Connection c = new Connection()) {
            String session = c.handshake();
            try {
                Reply deleted = c.send("DELETE", sessionToDelete, null);
                assertEquals(200, deleted.status, what + ": " + deleted);
                assertBodilessWithoutConnectionClose(what, deleted);

                assertToolsListServed(c, session, what);
            } finally {
                deleteQuietly(session);
            }
        }
    }

    // === Проверки ===

    /** {@code tools/list} по тому же соединению получает ответ 200 с непустым списком команд. */
    @SuppressWarnings("unchecked")
    private static void assertToolsListServed(Connection c, String session, String after) {
        Reply reply;
        try {
            reply = c.send("POST", session, TOOLS_LIST);
        } catch (IOException e) {
            throw new AssertionError("issue #16: after " + after + " the server closed the keep-alive connection "
                    + "instead of answering tools/list on it: " + e, e);
        }
        assertEquals(200, reply.status, "tools/list after " + after + ": " + reply);
        Object parsed = Json.parse(reply.body);
        assertTrue(parsed instanceof Map, "tools/list: the response is not a JSON object: " + reply.body);
        Object result = ((Map<String, Object>) parsed).get("result");
        assertTrue(result instanceof Map, "tools/list: no result object: " + reply.body);
        Object tools = ((Map<String, Object>) result).get("tools");
        assertTrue(tools instanceof List && !((List<?>) tools).isEmpty(),
                "tools/list after " + after + " must list the commands: " + reply.body);
    }

    /** Ответ без тела: длина объявлена нулевой, {@code Connection: close} не добавлен. */
    private static void assertBodilessWithoutConnectionClose(String what, Reply reply) {
        assertEquals("", reply.body, what + ": the response must stay without a body");
        assertEquals("0", reply.header("content-length"), what + ": " + reply);
        String connection = reply.header("connection");
        assertFalse(connection != null && connection.toLowerCase(Locale.ROOT).contains("close"),
                what + ": the response must not add 'Connection: close' — " + reply);
    }

    /** Завершает сессию по отдельному соединению; ошибки не бросает — это уборка после теста. */
    private static void deleteQuietly(String session) {
        try (Connection c = new Connection()) {
            c.send("DELETE", session, null);
        } catch (IOException | RuntimeException e) {
            // сервер мог уже остановиться
        }
    }

    // === Сырое соединение ===

    /** Ответ: статус, заголовки (имена — в нижнем регистре), тело. */
    private static final class Reply {
        final int status;
        final String statusLine;
        final List<String[]> headers;
        final String body;

        Reply(int status, String statusLine, List<String[]> headers, String body) {
            this.status = status;
            this.statusLine = statusLine;
            this.headers = headers;
            this.body = body;
        }

        String header(String lowerCaseName) {
            for (String[] h : headers) {
                if (h[0].equals(lowerCaseName)) {
                    return h[1];
                }
            }
            return null;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(statusLine);
            for (String[] h : headers) {
                sb.append(" | ").append(h[0]).append(": ").append(h[1]);
            }
            return sb.append(" | body: ").append(body).toString();
        }
    }

    /**
     * Одно TCP-соединение с {@code /mcp}: запросы HTTP/1.1 идут по нему друг за другом без
     * {@code Connection: close}, как у клиента с пулом; ответ каждого читается ровно до его конца.
     */
    private static final class Connection implements AutoCloseable {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final String host;
        private final String token;
        private long nextId = 1;

        Connection() throws IOException {
            URI endpoint = endpoint();
            socket = new Socket(endpoint.getHost(), endpoint.getPort());
            socket.setSoTimeout((int) McpLiveClient.DEFAULT_TIMEOUT.toMillis());
            in = socket.getInputStream();
            out = socket.getOutputStream();
            host = endpoint.getHost() + ":" + endpoint.getPort();
            token = bearerToken();
        }

        /** {@code initialize} и {@code notifications/initialized}; возвращает {@code Mcp-Session-Id}. */
        String handshake() throws IOException {
            String initialize = "{\"jsonrpc\":\"2.0\",\"id\":" + nextId++ + ",\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"" + McpLiveClient.PROTOCOL_VERSION + "\","
                    + "\"capabilities\":{},\"clientInfo\":{\"name\":\"sh3d-mcp-e2e-keepalive\",\"version\":\"1\"}}}";
            Reply init = send("POST", null, initialize);
            assertEquals(200, init.status, "initialize: " + init);
            String session = init.header("mcp-session-id");
            assertNotNull(session, "initialize must return Mcp-Session-Id: " + init);

            Reply ack = send("POST", session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            assertEquals(202, ack.status, "notifications/initialized: " + ack);
            return session;
        }

        Reply send(String method, String session, String json, String... extraHeaders) throws IOException {
            StringBuilder head = new StringBuilder();
            head.append(method).append(" /mcp HTTP/1.1\r\n");
            head.append("Host: ").append(host).append("\r\n");
            if (token != null) {
                head.append("Authorization: Bearer ").append(token).append("\r\n");
            }
            if (session != null) {
                head.append("Mcp-Session-Id: ").append(session).append("\r\n");
            }
            for (String h : extraHeaders) {
                head.append(h).append("\r\n");
            }
            byte[] payload = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
            if (json != null) {
                head.append("Content-Type: application/json\r\n");
                head.append("Accept: application/json, text/event-stream\r\n");
                head.append("Content-Length: ").append(payload.length).append("\r\n");
            }
            head.append("\r\n");
            out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(payload);
            out.flush();
            return read("HEAD".equals(method));
        }

        private Reply read(boolean head) throws IOException {
            String statusLine = readLine();
            int status = Integer.parseInt(statusLine.split(" ", 3)[1]);
            List<String[]> headers = new ArrayList<>();
            String line;
            while (!(line = readLine()).isEmpty()) {
                int colon = line.indexOf(':');
                headers.add(new String[] {
                    line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim()});
            }
            Reply partial = new Reply(status, statusLine, headers, "");
            if (head || status == 204 || status == 304) {
                return partial;
            }
            String length = partial.header("content-length");
            if (length == null) {
                throw new AssertionError("the response declares no Content-Length, so it ends only when the "
                        + "connection closes: " + partial);
            }
            byte[] body = new byte[Integer.parseInt(length.trim())];
            int off = 0;
            while (off < body.length) {
                int n = in.read(body, off, body.length - off);
                if (n < 0) {
                    throw new EOFException("the server closed the connection in the middle of the body");
                }
                off += n;
            }
            return new Reply(status, statusLine, headers, new String(body, StandardCharsets.UTF_8));
        }

        /** Строка до CRLF; конец потока до неё — {@link EOFException}. */
        private String readLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int b;
            while ((b = in.read()) != '\n') {
                if (b == -1) {
                    throw new EOFException("the server closed the connection");
                }
                if (b != '\r') {
                    line.write(b);
                }
            }
            return new String(line.toByteArray(), StandardCharsets.ISO_8859_1);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
