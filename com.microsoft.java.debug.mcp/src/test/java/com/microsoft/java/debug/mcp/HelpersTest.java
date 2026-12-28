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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.google.gson.JsonParser;

/**
 * Tests the small helpers.
 */
public class HelpersTest {
    /** What {@link Text#limit(String)} adds. The tools must not need it, see {@link LimitsTest}. */
    static final String CUT_NOTE = "... (cut, because it is too long)";

    @Rule
    public final TemporaryFolder root = new TemporaryFolder();

    @Test
    public void testTextOnOneLine() {
        String strange = "a\\b\r\n\t\u0000\u001b\u200b\u202e\u2028\ud800 \u4e2d\ud83d\ude00\u00e9";
        assertEquals("a\\\\b\\r\\n\\t\\u0000\\u001b\\u200b\\u202e\\u2028\\ud800 \u4e2d\ud83d\ude00\u00e9", Text.escape(strange, 100));
        assertEquals("a\\b\\r\\n\\t\\u0000\\u001b\\u200b\\u202e\\u2028\\ud800 \u4e2d\ud83d\ude00\u00e9", Text.oneLine(strange, 100));
        assertEquals("a\\b\n\t\\u0000\\u001b\\u200b\\u202e\\u2028\\ud800 \u4e2d\ud83d\ude00\u00e9", Text.clean(strange, 100));
    }

    @Test
    public void testLiterals() {
        // What is shown can be used as a new value.
        String strange = "a\\b\r\n\t\u0000\u001b\u200b\u202e\u2028\ud800 \u4e2d\ud83d\ude00\u00e9\\";
        assertEquals('"' + strange + '"', Text.unescape('"' + Text.escape(strange, 100) + '"'));
        assertEquals("\"\b\f \"'A7\0008?8\"", Text.unescape("\"\\b\\f\\s\\\"\\'\\uu00417\\08\\778\""));
        assertEquals("\"\u00ff'\nx\"", Text.unescape("\"\\377'\nx\""));
        assertEquals("\"\"", Text.unescape("\"\""));
        assertEquals("'\"'", Text.unescape("'\"'"));
        assertEquals("'''", Text.unescape("'\\''"));
        for (String text : List.of("\"", "\"a", "\"a'", "\"a\\\"", "\"a\" + \"b\"", "\"\\d+\"", "\"C:\\Users\"", "\"\\u12\"", "''a'", "'\\'", "\"a\" ")) {
            assertNull(text, Text.unescape(text));
        }
    }

    @Test
    public void testLongTextLosesItsMiddle() {
        assertEquals("0123456789", Text.oneLine("0123456789", 10));
        assertEquals("a".repeat(17) + "... (67 characters cut) ..." + "b".repeat(16), Text.oneLine("a".repeat(50) + "b".repeat(50), 60));
        // It is the size of the shown text that counts.
        assertEquals("\\n".repeat(30), Text.oneLine("\n".repeat(30), 60));
        assertContains(Text.oneLine("\n".repeat(31), 60), " characters cut) ...");
        assertEquals("\"" + "x".repeat(120) + "\"", Text.quote("x".repeat(120)));
        String name = Text.quote("pool-" + "x".repeat(200) + "-thread-1");
        assertTrue(name, name.startsWith("\"pool-xxx") && name.endsWith("xxx-thread-1\"") && Text.countBytes(name) <= 122);
    }

    @Test
    public void testLongTextFits() {
        for (String part : List.of("x", "\u0000", "\u4e2d", "\ud83d\ude00", "x\u0000\u4e2d")) {
            for (int size : new int[] {60, 61, 62, 63, 1_000}) {
                String text = Text.escape(part.repeat(10_000), size);
                assertTrue(text, Text.countBytes(text) <= size && Text.countBytes(text) > size - 30);
                // A character that consists of two units is not cut in the middle.
                String shownPart = Text.escape(part, 100);
                assertTrue(text, text.matches(String.format("(%1$s)*x?(\\\\u0000)?... \\(\\d+ characters cut\\) ...(\\\\u0000)?\u4e2d?(%1$s)*",
                        Pattern.quote(shownPart))));
            }
        }
    }

    @Test
    public void testLimitOfResult() {
        String text = "x".repeat(Text.MAX_BYTES);
        assertEquals(text, Text.limit(text));
        text = Text.limit("\u4e2d".repeat(Text.MAX_BYTES));
        assertTrue(text, text.matches("\u4e2d+\n" + Pattern.quote(CUT_NOTE)));
        assertTrue(Text.countBytes(text) + " bytes", Text.countBytes(text) <= Text.MAX_BYTES && Text.countBytes(text) > Text.MAX_BYTES - 3);
    }

    @Test
    public void testTextBuilder() {
        TextBuilder text = new TextBuilder().add("\u4e2d");
        assertEquals(4, text.getSize());
        // Lines are only added completely, and in the given order.
        assertEquals(2, text.addWhileRoom(List.of("a", "b", "cccc", "d"), 10));
        assertEquals("\u4e2d\na\nb", text.toString());
        assertEquals(8, text.getSize());
    }

    @Test
    public void testListInTextBuilder() {
        assertEquals("- a\n- b", new TextBuilder().addList(List.of("a", "b"), 100, "").toString());
        assertEquals("- aaaa\n- bbbb\n- and 2 more, see there", new TextBuilder().addList(List.of("aaaa", "bbbb", "cccc", "d"), 15, ", see there").toString());
    }

    private static void assertContains(String text, String part) {
        assertTrue(text, text.contains(part));
    }

    private static Arguments arguments(String json) {
        return new Arguments(JsonParser.parseString(json).getAsJsonObject());
    }

    @Test
    public void testArguments() throws Exception {
        Arguments arguments = arguments("{'number':28,'text':' 28 ','decimal':28.0,'big':9223372036854775807,'flag':'TRUE','empty':'','nothing':null}");
        assertEquals(28L, (long) arguments.getLong("number"));
        assertEquals(28L, (long) arguments.getLong("text"));
        assertEquals(28L, (long) arguments.getLong("decimal"));
        assertEquals(Long.MAX_VALUE, (long) arguments.getLong("big"));
        assertEquals("28", arguments.getString("number"));
        assertTrue(arguments.getBoolean("flag"));
        assertFalse(arguments.has("empty") || arguments.has("nothing") || arguments.has("missing"));
        assertEquals(null, arguments.getString("empty"));
        assertEquals(null, arguments.getLong("nothing"));
        assertEquals(null, arguments.getBoolean("missing"));
        assertEquals(7, arguments.getInt("missing", 7, 1));
    }

    @Test
    public void testWrongNumbers() {
        for (String value : List.of("1.5", "'a'", "true", "[1]", "{}", "1e30", "9223372036854775808")) {
            try {
                arguments("{'number':" + value + "}").getLong("number");
                fail(value + " was accepted");
            } catch (ToolException e) {
                assertTrue(e.getMessage(), e.getMessage().startsWith("'number' must be a whole number, not "));
            }
        }
        for (String value : List.of("-1", "2147483648")) {
            try {
                arguments("{'number':" + value + "}").getInt("number", 0, 0);
                fail(value + " was accepted");
            } catch (ToolException e) {
                assertEquals("'number' must be at least 0, not " + value + ".", e.getMessage());
            }
        }
    }

    @Test
    public void testWorkingFolder() throws Exception {
        Path project = Files.createDirectories(root.getRoot().toPath().resolve("a/project"));
        WorkingFolder folder = new WorkingFolder(project);
        assertEquals(project.resolve("src").resolve("A.java").toString(), folder.resolve("src/../src/A.java"));
        assertEquals(project.resolveSibling("B.java").toString(), folder.resolve(project.resolveSibling("B.java").toString()));
        assertEquals("file:///a/A.java", folder.resolve("file:///a/A.java"));
        assertEquals(project.toString(), folder.toString());

        assertEquals(0, folder.distanceTo(project.toString()));
        assertEquals(1, folder.distanceTo(project.getParent().toString()));
        assertEquals(2, folder.distanceTo(project.resolve("b/c").toString()));
        assertEquals(1, folder.distanceTo("/somewhere", project.resolve("b/c").toString(), project.resolve("b").toString()));
        assertEquals(-1, folder.distanceTo(project + "2"));
        assertEquals(-1, folder.distanceTo());
        if (System.getProperty("os.name").startsWith("Windows")) {
            assertEquals(0, folder.distanceTo(project.toString().toUpperCase(Locale.ROOT)));
            assertEquals(2, folder.distanceTo((project + "\\b\\c").toLowerCase(Locale.ROOT)));
        }
    }
}
