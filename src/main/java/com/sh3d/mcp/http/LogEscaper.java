package com.sh3d.mcp.http;

/** Экранирование внешних данных для однострочных сообщений журнала. */
public final class LogEscaper {

    private static final String HEX = "0123456789ABCDEF";

    private LogEscaper() {
    }

    /** Обратимое экранирование значения до передачи в журнал, включая обратную косую. */
    public static String escape(String value) {
        return escape(value, true);
    }

    /** Страховка файлового журнала: сохраняет обратные косые, в том числе в путях Windows. */
    public static String escapeControls(String value) {
        return escape(value, false);
    }

    private static String escape(String value, boolean escapeBackslash) {
        if (value == null) {
            return "null";
        }
        StringBuilder escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (escapeBackslash && c == '\\') {
                escaped.append("\\\\");
            } else if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                escaped.append("\\u");
                for (int shift = 12; shift >= 0; shift -= 4) {
                    escaped.append(HEX.charAt((c >> shift) & 0xF));
                }
            } else {
                escaped.append(c);
            }
        }
        return escaped.toString();
    }
}
