package com.sh3d.mcp.command;

import com.sh3d.mcp.bridge.CommandException;
import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.util.InputLimits;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Реестр команд: связывает имя action с обработчиком CommandHandler.
 */
public class CommandRegistry {

    private final Map<String, CommandHandler> handlers = new LinkedHashMap<>();

    /**
     * Регистрирует обработчик для указанного имени команды.
     */
    public void register(String action, CommandHandler handler) {
        if (action == null || action.isEmpty()) {
            throw new IllegalArgumentException("Action name must not be null or empty");
        }
        if (handler == null) {
            throw new IllegalArgumentException("Handler must not be null");
        }
        handlers.put(action, handler);
    }

    /**
     * Маршрутизирует запрос к соответствующему обработчику.
     *
     * @return Response от обработчика, или error если команда неизвестна
     */
    public Response dispatch(Request request, HomeAccessor accessor) {
        String action = request.getAction();
        CommandHandler handler = handlers.get(action);
        if (handler == null) {
            return Response.error("Unknown action: " + action);
        }
        try {
            String typeError = validateStringParameters(request, handler);
            if (typeError != null) {
                return Response.error(typeError);
            }
            // Проверка по схеме распространяется и на новые команды и подкоманды пакета.
            if (handler instanceof CommandDescriptor) {
                String limitError = InputLimits.validateCentimeters(request,
                        ((CommandDescriptor) handler).getSchema());
                if (limitError != null) {
                    return Response.error(limitError);
                }
            }
            Response response = handler.execute(request, accessor);
            return appendWarnings(request, response);
        } catch (CommandException e) {
            return Response.error(e.getMessage());
        } catch (Exception e) {
            return Response.error("Internal error: " + e.getMessage());
        }
    }

    /**
     * Проверяет только строковые свойства верхнего уровня до любых действий обработчика.
     * Пределы сантиметров проверяются отдельно; прочие правила остаются у команд.
     */
    private String validateStringParameters(Request request, CommandHandler handler) {
        if (!(handler instanceof CommandDescriptor)) {
            return null;
        }
        Object properties = ((CommandDescriptor) handler).getSchema().get("properties");
        if (!(properties instanceof Map)) {
            return null;
        }
        for (Map.Entry<?, ?> property : ((Map<?, ?>) properties).entrySet()) {
            if (!(property.getValue() instanceof Map)) {
                continue;
            }
            Object type = ((Map<?, ?>) property.getValue()).get("type");
            if (!("string".equals(type) || type instanceof List && ((List<?>) type).contains("string"))) {
                continue;
            }
            String name = (String) property.getKey();
            Object value = request.peekParam(name);
            if (value != null && !(value instanceof String)) {
                String jsonType = value instanceof Number ? "number"
                        : value instanceof Boolean ? "boolean"
                        : value instanceof List ? "array" : "object";
                return "Invalid parameter '" + name + "': expected string, got " + jsonType;
            }
        }
        return null;
    }

    /**
     * Checks for unrecognized parameters after handler execution.
     * If any are found, adds a {@code _warnings} field to the response data.
     */
    private Response appendWarnings(Request request, Response response) {
        if (!response.isOk()) {
            return response;
        }
        Set<String> unknown = request.getUnrecognizedKeys();
        if (unknown.isEmpty()) {
            return response;
        }
        Map<String, Object> data = response.getData();
        Map<String, Object> newData = new LinkedHashMap<>(data != null ? data : Collections.emptyMap());
        List<String> warnings = new ArrayList<>();
        warnings.add("Unknown parameters ignored: " + unknown);
        newData.put("_warnings", warnings);
        return Response.ok(newData);
    }

    /**
     * Проверяет, зарегистрирован ли обработчик для данной команды.
     */
    public boolean hasHandler(String action) {
        return handlers.containsKey(action);
    }

    /**
     * Возвращает неизменяемое представление зарегистрированных обработчиков.
     * Используется McpRequestHandler для итерации при tools/list.
     */
    public Map<String, CommandHandler> getHandlers() {
        return Collections.unmodifiableMap(handlers);
    }
}
