/*******************************************************************************
* Copyright (c) 2026 Microsoft Corporation and others.
* All rights reserved. This program and the accompanying materials
* are made available under the terms of the Eclipse Public License v1.0
* which accompanies this distribution, and is available at
* http://www.eclipse.org/legal/epl-v10.html
*
* Contributors:
*     Microsoft Corporation - initial API and implementation
*******************************************************************************/

package com.microsoft.java.debug.mcp;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns data of the debugged program into text for a language model. Such data can contain anything and be of any length, so whoever shows it says
 * how many bytes it may take. Of a longer one, the middle is left out: the beginning and the end say most about a name, a path or a message.
 */
final class Text {
    /** Clients complain about results of more than 10,000 tokens. A token has at least one byte, so this is always less. */
    static final int MAX_BYTES = 9_900;

    private static final int MAX_NAME_BYTES = 120;
    private static final String SPECIAL = "\n\r\t\\";
    private static final String ESCAPES = "nrt\\";
    /** What can follow a backslash in Java: a code in hexadecimal or octal digits, or one of the letters below. */
    private static final Pattern ESCAPE = Pattern.compile("u+(\\p{XDigit}{4})|([0-3]?[0-7]{1,2})|([btnfrs\"'\\\\])");
    private static final String ESCAPE_LETTERS = "btnfrs\"'\\";
    private static final String ESCAPED_CHARACTERS = "\b\t\n\f\r \"'\\";

    private Text() {
    }

    static int countBytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * Shows a value on one line, as it would look in a Java string literal.
     */
    static String escape(String value, int maxBytes) {
        return fit(value, maxBytes, "");
    }

    /**
     * Replaces the escape sequences in a Java literal by the characters that they stand for, the reverse of {@link #escape}.
     *
     * @param literal a text that begins with a quote
     * @return the text with its quotes, or null if it is not a complete literal
     */
    static String unescape(String literal) {
        String quote = literal.substring(0, 1);
        if (literal.length() < 2 || !literal.endsWith(quote)) {
            return null;
        }
        StringBuilder result = new StringBuilder(quote);
        Matcher escape = ESCAPE.matcher(literal);
        int last = literal.length() - 1;
        int position = 1;
        while (position < last) {
            char character = literal.charAt(position++);
            if (character == quote.charAt(0)) {
                return null;
            } else if (character != '\\') {
                result.append(character);
            } else if (!escape.region(position, last).lookingAt()) {
                return null;
            } else {
                position = escape.end();
                result.append(escape.group(1) != null ? (char) Integer.parseInt(escape.group(1), 16)
                        : escape.group(2) != null ? (char) Integer.parseInt(escape.group(2), 8)
                        : ESCAPED_CHARACTERS.charAt(ESCAPE_LETTERS.indexOf(escape.group(3))));
            }
        }
        return result.append(quote).toString();
    }

    /**
     * Shows a name, a path or a message on one line. The backslashes of a path stay as they are, so that it can be copied.
     */
    static String oneLine(String text, int maxBytes) {
        return fit(text, maxBytes, "\\");
    }

    /**
     * Shows a text with its line breaks.
     */
    static String clean(String text, int maxBytes) {
        return fit(text.replace("\r\n", "\n"), maxBytes, "\\\n\t");
    }

    /**
     * Shows a name that the program, the user or an agent chose, for example that of a thread.
     */
    static String quote(String name) {
        return '"' + oneLine(name, MAX_NAME_BYTES) + '"';
    }

    /**
     * Shows as much of a text as fits.
     *
     * @param maxBytes the size that the result may have. The note about what is missing needs about 40 bytes of it.
     */
    private static String fit(String text, int maxBytes, String kept) {
        // Each character takes at least one byte, but many take more.
        int length = Math.min(text.length(), maxBytes);
        String shown = show(cut(text, length), kept);
        while (countBytes(shown) > maxBytes) {
            length = (int) ((long) length * maxBytes / countBytes(shown));
            shown = show(cut(text, length), kept);
        }
        return shown;
    }

    /**
     * Leaves out the middle of a long text and says how much that is, so that nobody takes the rest for the whole text.
     */
    private static String cut(String text, int maxLength) {
        if (text.length() <= maxLength) {
            return text;
        }
        int start = (maxLength + 1) / 2;
        int end = text.length() - maxLength / 2;
        // Some characters consist of a pair that belongs together.
        if (start > 0 && Character.isHighSurrogate(text.charAt(start - 1))) {
            start--;
        }
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) {
            end++;
        }
        return String.format("%s... (%d characters cut) ...%s", text.substring(0, start), end - start, text.substring(end));
    }

    /**
     * Makes everything visible that a reader could overlook, except for some characters that stay as they are.
     */
    private static String show(String text, String kept) {
        StringBuilder result = new StringBuilder();
        text.codePoints().forEach(character -> {
            int index = SPECIAL.indexOf(character);
            if (kept.indexOf(character) >= 0 || index < 0 && isVisible(character)) {
                result.appendCodePoint(character);
            } else if (index >= 0) {
                result.append('\\').append(ESCAPES.charAt(index));
            } else {
                for (char unit : Character.toChars(character)) {
                    result.append(String.format("\\u%04x", (int) unit));
                }
            }
        });
        return result.toString();
    }

    private static boolean isVisible(int character) {
        switch (Character.getType(character)) {
            case Character.CONTROL:
            case Character.FORMAT:
            case Character.SURROGATE:
            case Character.LINE_SEPARATOR:
            case Character.PARAGRAPH_SEPARATOR:
                return false;
            default:
                return true;
        }
    }

    /**
     * Cuts a result that is too long in spite of everything.
     */
    static String limit(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= MAX_BYTES) {
            return text;
        }
        String note = "\n... (cut, because it is too long)";
        int end = MAX_BYTES - note.length();
        while ((bytes[end] & 0xC0) == 0x80) {
            // The cut would hit the middle of a character.
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8) + note;
    }
}
