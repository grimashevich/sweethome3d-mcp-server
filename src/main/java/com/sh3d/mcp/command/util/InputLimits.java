package com.sh3d.mcp.command.util;

import com.sh3d.mcp.protocol.Request;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Общие пределы входных значений, соответствующие диалогам Sweet Home 3D. */
public final class InputLimits {
    private static final int CENTIMETER_LIMIT = 100000;
    private static final Pattern CENTIMETERS = Pattern.compile(
            "(?i)(?<![a-z])(?:cm|centimet(?:er|re)s?)(?![a-z])");

    private InputLimits() {
    }

    /** Проверяет параметры по схеме, не отмечая их прочитанными обработчиком. */
    public static String validateCentimeters(Request request, Map<String, Object> schema) {
        Object properties = schema.get("properties");
        if (properties instanceof Map) {
            boolean centimeters = usesCentimeters(schema);
            for (Map.Entry<?, ?> property : ((Map<?, ?>) properties).entrySet()) {
                if (property.getKey() instanceof String && property.getValue() instanceof Map) {
                    String name = (String) property.getKey();
                    String error = validateValue(request.peekParam(name),
                            (Map<?, ?>) property.getValue(), name, centimeters);
                    if (error != null) {
                        return error;
                    }
                }
            }
        }
        return null;
    }

    private static String validateValue(Object value, Map<?, ?> schema, String path,
                                        boolean inheritedCentimeters) {
        boolean centimeters = inheritedCentimeters || usesCentimeters(schema);
        Object type = schema.get("type");
        boolean numeric = "number".equals(type) || "integer".equals(type)
                || type instanceof List && (((List<?>) type).contains("number")
                || ((List<?>) type).contains("integer"));
        if (centimeters && numeric) {
            String error = validateAbsoluteLimit(value, path, CENTIMETER_LIMIT);
            if (error != null) {
                return error;
            }
        }

        Object properties = schema.get("properties");
        if (value instanceof Map && properties instanceof Map) {
            for (Map.Entry<?, ?> property : ((Map<?, ?>) properties).entrySet()) {
                if (property.getKey() instanceof String && property.getValue() instanceof Map) {
                    String name = (String) property.getKey();
                    String error = validateValue(((Map<?, ?>) value).get(name),
                            (Map<?, ?>) property.getValue(), path + "." + name, centimeters);
                    if (error != null) {
                        return error;
                    }
                }
            }
        }

        Object items = schema.get("items");
        if (value instanceof List) {
            List<?> values = (List<?>) value;
            for (int i = 0; i < values.size(); i++) {
                Object itemSchema = items instanceof List
                        ? (i < ((List<?>) items).size() ? ((List<?>) items).get(i) : schema.get("additionalItems"))
                        : items;
                if (itemSchema instanceof Map) {
                    String error = validateValue(values.get(i), (Map<?, ?>) itemSchema,
                            path + "[" + i + "]", centimeters);
                    if (error != null) {
                        return error;
                    }
                }
            }
        }
        return null;
    }

    private static boolean usesCentimeters(Map<?, ?> schema) {
        Object description = schema.get("description");
        return description instanceof String && CENTIMETERS.matcher((String) description).find();
    }

    /** Проверяет исходное число до округления в float; прочие проверки остаются у команды. */
    public static String validateAbsoluteLimit(Object value, String path, int limit) {
        double number;
        if (value instanceof Number) {
            number = ((Number) value).doubleValue();
        } else if (value instanceof String) {
            try {
                number = Double.parseDouble((String) value);
            } catch (NumberFormatException e) {
                return null;
            }
        } else {
            return null;
        }
        // Существующая проверка конечности сохраняет свои сообщения об ошибках.
        if (Double.isFinite(number) && Math.abs(number) > limit) {
            return "Parameter '" + path + "' is too large in absolute value: must be a finite number between -"
                    + limit + " and " + limit
                    + ", got " + value;
        }
        return null;
    }
}
