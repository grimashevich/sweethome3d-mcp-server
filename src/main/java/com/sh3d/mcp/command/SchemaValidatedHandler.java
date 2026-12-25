package com.sh3d.mcp.command;

import com.sh3d.mcp.bridge.HomeAccessor;
import com.sh3d.mcp.command.util.InputLimits;
import com.sh3d.mcp.protocol.Request;
import com.sh3d.mcp.protocol.Response;

/**
 * Общая проверка сантиметровых входов и при прямом вызове обработчика.
 * Команды с такими параметрами наследуют этот класс, чтобы проверка всегда
 * предшествовала работе с моделью, независимо от способа вызова.
 */
public abstract class SchemaValidatedHandler implements CommandHandler, CommandDescriptor {
    @Override
    public final Response execute(Request request, HomeAccessor accessor) {
        String error = InputLimits.validateCentimeters(request, getSchema());
        return error != null ? Response.error(error) : executeValidated(request, accessor);
    }

    protected abstract Response executeValidated(Request request, HomeAccessor accessor);
}
