package com.sh3d.mcp;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Проверки контракта «журнал без подделки строк»: всё, что приходит из запроса или конфигурации и пишется в журнал
 * плагина, остаётся в своей записи одной строкой. Управляющие символы ({@link Character#isISOControl}), U+2028 и
 * U+2029 экранированы обратимо — обратная косая, буква {@code u} и четыре шестнадцатеричные цифры; сама обратная
 * косая тоже экранирована (её форма тестами не задаётся).
 */
public final class SpecLogLines {

    /** Маркер подделанной записи: по нему видно, что значение попало в журнал. */
    public static final String MARKER = "FORGED-ENTRY";

    /**
     * Символы, которыми подделывают записи журнала или вывод терминала: CR, LF, NUL, TAB, ESC, DEL, NEL,
     * разделители строк Unicode, прочие управляющие C0 и C1 (CSI).
     */
    public static final char[] INJECTED = {
        '\r', '\n', '\u0000', '\t', '\u001b', '\u007f', '\u0085', ' ', ' ', '\u0001', '\u009b',
    };

    private SpecLogLines() {
    }

    /** Символ, который в журнале начинает новую строку или управляет выводом. */
    public static boolean breaksLine(char c) {
        return Character.isISOControl(c) || c == ' ' || c == ' ';
    }

    /** Текст для сообщения об ошибке: управляющие символы видны как {@code <U+XXXX>}. */
    public static String visible(Object value) {
        String text = String.valueOf(value);
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            sb.append(breaksLine(c) ? String.format("<U+%04X>", (int) c) : String.valueOf(c));
        }
        return sb.toString();
    }

    /** Снимает экранирование вида «обратная косая, u, четыре шестнадцатеричные цифры»; прочее оставляет как есть. */
    public static String unescape(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 6 <= text.length() && text.charAt(i + 1) == 'u' && isHex(text, i + 2, i + 6)) {
                sb.append((char) Integer.parseInt(text.substring(i + 2, i + 6), 16));
                i += 5;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static boolean isHex(String text, int from, int to) {
        for (int i = from; i < to; i++) {
            if (Character.digit(text.charAt(i), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /** В записи нет ни одного символа, который начинает строку или управляет выводом. */
    public static void assertNoLineBreak(String record, String context) {
        for (int i = 0; i < record.length(); i++) {
            char c = record.charAt(i);
            assertFalse(breaksLine(c), String.format("log record carries U+%04X from %s: %s",
                    (int) c, context, visible(record)));
        }
    }

    /**
     * Записи одной строкой, и хотя бы в одной из них значение восстанавливается снятием экранирования
     * (значение без обратной косой).
     */
    public static void assertLoggedOnOneLine(List<String> records, String original) {
        assertFalse(records.isEmpty(), "the value must reach the log: " + visible(original));
        boolean recovered = false;
        for (String record : records) {
            assertNoLineBreak(record, visible(original));
            recovered |= unescape(record).contains(original);
        }
        assertTrue(recovered, "the logged value must be recoverable by unescaping: " + visible(original)
                + " in " + visible(records));
    }
}
