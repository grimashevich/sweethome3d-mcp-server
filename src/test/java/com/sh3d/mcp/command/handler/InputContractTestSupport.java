package com.sh3d.mcp.command.handler;

import com.eteks.sweethome3d.model.Home;
import com.eteks.sweethome3d.model.HomeFurnitureGroup;
import com.eteks.sweethome3d.model.HomeObject;
import com.eteks.sweethome3d.model.HomePieceOfFurniture;
import com.eteks.sweethome3d.viewcontroller.ExportableView;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.CommandRegistry;
import com.sh3d.mcp.http.McpRequestHandler;
import com.sh3d.mcp.plugin.SH3DMcpPlugin;
import com.sh3d.mcp.protocol.JsonUtil;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Клиент MCP в памяти: настоящий реестр и HTTP-обработчик, без сетевого сервера. */
final class InputContractTestSupport {
    private InputContractTestSupport() {
    }

    static CommandRegistry registry() {
        try {
            Method factory = SH3DMcpPlugin.class.getDeclaredMethod("createCommandRegistry", ExportableView.class);
            factory.setAccessible(true);
            return (CommandRegistry) factory.invoke(new SH3DMcpPlugin(), (Object) null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Не удалось создать реестр команд плагина", e);
        }
    }

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }

    static List<Object> list(Object... values) {
        return new ArrayList<>(Arrays.asList(values));
    }

    /** Журнал замечает даже изменение с последующим откатом, которое не видно в конечном слепке. */
    static List<String> recordChanges(Home home) {
        List<String> changes = new ArrayList<>();
        home.addWallsListener(event -> changes.add("walls: " + event.getType()));
        home.addRoomsListener(event -> changes.add("rooms: " + event.getType()));
        home.addFurnitureListener(event -> changes.add("furniture: " + event.getType()));
        home.addLabelsListener(event -> changes.add("labels: " + event.getType()));
        home.addDimensionLinesListener(event -> changes.add("dimensionLines: " + event.getType()));
        home.addPolylinesListener(event -> changes.add("polylines: " + event.getType()));
        home.addLevelsListener(event -> changes.add("levels: " + event.getType()));
        home.addSelectionListener(event -> changes.add("selection"));
        for (Home.Property property : Home.Property.values()) {
            home.addPropertyChangeListener(property, event -> {
                if (event.getSource() == home) {
                    changes.add("home: " + event.getPropertyName());
                }
            });
        }
        home.getWalls().forEach(object -> watch(object, changes));
        home.getRooms().forEach(object -> watch(object, changes));
        home.getFurniture().forEach(object -> watch(object, changes));
        home.getLabels().forEach(object -> watch(object, changes));
        home.getDimensionLines().forEach(object -> watch(object, changes));
        home.getPolylines().forEach(object -> watch(object, changes));
        home.getLevels().forEach(object -> watch(object, changes));
        home.getStoredCameras().forEach(object -> watch(object, changes));
        watch(home.getTopCamera(), changes);
        watch(home.getObserverCamera(), changes);
        watch(home.getEnvironment(), changes);
        watch(home.getCompass(), changes);
        return changes;
    }

    private static void watch(HomeObject object, List<String> changes) {
        object.addPropertyChangeListener(event -> {
            if (event.getSource() == object) {
                changes.add(object.getId() + ": " + event.getPropertyName());
            }
        });
        if (object instanceof HomeFurnitureGroup) {
            for (HomePieceOfFurniture member : ((HomeFurnitureGroup) object).getFurniture()) {
                watch(member, changes);
            }
        }
    }

    static String text(Map<String, Object> result) {
        Object content = result.get("content");
        if (content instanceof List) {
            for (Object block : (List<?>) content) {
                if (block instanceof Map && "text".equals(((Map<?, ?>) block).get("type"))) {
                    return String.valueOf(((Map<?, ?>) block).get("text"));
                }
            }
        }
        throw new IllegalStateException("В ответе нет текстового блока: " + result);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> data(Map<String, Object> result) {
        Object parsed = JsonUtil.parse(text(result));
        if (!(parsed instanceof Map)) {
            throw new IllegalStateException("Ожидался объект данных: " + text(result));
        }
        return (Map<String, Object>) parsed;
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> batchResults(Map<String, Object> result) {
        Object entries = data(result).get("results");
        if (!(entries instanceof List)) {
            throw new IllegalStateException("В ответе пакета нет results: " + text(result));
        }
        return (List<Map<String, Object>>) entries;
    }

    static final class McpClient {
        private final McpRequestHandler handler;
        private final String session;
        private int nextId = 1;

        McpClient(HomeAccessor accessor) {
            handler = new McpRequestHandler(registry(), accessor);
            MemoryExchange initialized = post(map("jsonrpc", "2.0", "id", 0, "method", "initialize",
                    "params", map("protocolVersion", "2025-03-26")), null);
            session = initialized.responseHeaders.getFirst("Mcp-Session-Id");
            if (session == null) {
                throw new IllegalStateException("Сессия MCP не открыта: " + initialized.body());
            }
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> call(String command, Map<String, Object> arguments) {
            MemoryExchange exchange = post(map("jsonrpc", "2.0", "id", nextId++, "method", "tools/call",
                    "params", map("name", command, "arguments", arguments)), session);
            Map<String, Object> reply = (Map<String, Object>) JsonUtil.parse(exchange.body());
            Object result = reply.get("result");
            if (!(result instanceof Map)) {
                throw new IllegalStateException("Нет результата tools/call: " + exchange.body());
            }
            return (Map<String, Object>) result;
        }

        private MemoryExchange post(Map<String, Object> body, String sessionId) {
            MemoryExchange exchange = new MemoryExchange(JsonUtil.serialize(body), sessionId);
            try {
                handler.handle(exchange);
            } catch (IOException e) {
                throw new IllegalStateException("Ошибка обмена MCP в памяти", e);
            }
            return exchange;
        }
    }

    private static final class MemoryExchange extends HttpExchange {
        private final Headers requestHeaders = new Headers();
        private final Headers responseHeaders = new Headers();
        private final Map<String, Object> attributes = new LinkedHashMap<>();
        private final ByteArrayOutputStream response = new ByteArrayOutputStream();
        private InputStream request;
        private OutputStream output = response;
        private int responseCode = -1;

        MemoryExchange(String body, String session) {
            request = new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8));
            requestHeaders.set("Content-Type", "application/json");
            if (session != null) {
                requestHeaders.set("Mcp-Session-Id", session);
            }
        }

        String body() {
            return new String(response.toByteArray(), StandardCharsets.UTF_8);
        }

        @Override public Headers getRequestHeaders() { return requestHeaders; }
        @Override public Headers getResponseHeaders() { return responseHeaders; }
        @Override public URI getRequestURI() { return URI.create("/mcp"); }
        @Override public String getRequestMethod() { return "POST"; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return request; }
        @Override public OutputStream getResponseBody() { return output; }
        @Override public void sendResponseHeaders(int code, long length) { responseCode = code; }
        @Override public InetSocketAddress getRemoteAddress() { return InetSocketAddress.createUnresolved("localhost", 12345); }
        @Override public int getResponseCode() { return responseCode; }
        @Override public InetSocketAddress getLocalAddress() { return InetSocketAddress.createUnresolved("localhost", 9877); }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return attributes.get(name); }
        @Override public void setAttribute(String name, Object value) { attributes.put(name, value); }
        @Override public void setStreams(InputStream input, OutputStream output) {
            this.request = input;
            this.output = output;
        }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }
}
