package com.ekyc.worker.common;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * Reads a module's own source, so that a rule about what the module may DEPEND ON can be
 * checked mechanically.
 *
 * <p><strong>WHY THIS EXISTS.</strong> Decision D25 says the bank path and the customer path
 * are independent, and MASTER.md task 9.7 says the webhook module must not read
 * {@code notify_customer_on_decision} anywhere. A rule stated in a comment is a rule that a
 * future change can break without anything failing: the module would keep working, the
 * coupling would keep working, and the two paths would keep working — until the day a bank
 * turns the customer switch off and its webhooks stop.
 *
 * <p>So the rule is checked against the CODE, mechanically, and the check lives in the test
 * sources where it cannot be shipped by accident.
 *
 * <p><strong>WHY COMMENTS AND STRING LITERALS ARE STRIPPED FIRST.</strong> Because the
 * module's own prose legitimately names the thing it must not depend on — "the notification
 * module does not read {@code notify_bank_on_decision} either" is the sentence that explains
 * why the paths are independent, and deleting it to satisfy a test would make the code worse.
 * What the rule forbids is a CODE dependency: an import, a call, a column name in a query.
 *
 * <p><strong>AND WHY THE STRIPPER IS A STATE MACHINE RATHER THAN A REGULAR EXPRESSION.</strong>
 * Because a regular expression gets the case of a {@code //} inside a string literal wrong,
 * and getting that wrong means the check silently stops checking — which is the worst
 * possible failure for a check whose whole job is to fail.
 */
public final class SourceCodeAssertions {

    /**
     * No instances.
     */
    private SourceCodeAssertions() {
    }

    /**
     * The {@code .java} files of a package's main-source directory.
     *
     * @param packagePath the package's path under {@code src/main/java}
     * @return the file paths, sorted, so a failure names them in a stable order
     */
    public static List<String> packageSources(String packagePath) {
        File directory = new File("src/main/java/" + packagePath);
        File[] files = directory.listFiles((dir, name) -> name.endsWith(".java"));
        if (files == null) {
            return List.of();
        }
        return Arrays.stream(files)
                .map(File::getPath)
                .sorted()
                .toList();
    }

    /**
     * Reads a file's contents.
     *
     * @param path the path
     * @return the contents
     */
    public static String readFile(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (IOException e) {
            throw new AssertionError("could not read " + path, e);
        }
    }

    /**
     * Strips a Java source file's COMMENTS and STRING LITERALS, leaving the code.
     *
     * @param source the Java source
     * @return the source with comments and string literals replaced by spaces
     */
    public static String stripCommentsAndStrings(String source) {
        StringBuilder out = new StringBuilder(source.length());
        boolean inLineComment = false;
        boolean inBlockComment = false;
        boolean inString = false;
        boolean inChar = false;
        boolean escaped = false;

        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }

            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    out.append("  ");
                    i++;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }

            if (inString) {
                if (escaped) {
                    escaped = false;
                    out.append(' ');
                } else if (c == '\\') {
                    escaped = true;
                    out.append(' ');
                } else if (c == '"') {
                    inString = false;
                    out.append(' ');
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }

            if (inChar) {
                if (escaped) {
                    escaped = false;
                    out.append(' ');
                } else if (c == '\\') {
                    escaped = true;
                    out.append(' ');
                } else if (c == '\'') {
                    inChar = false;
                    out.append(' ');
                } else {
                    out.append(' ');
                }
                continue;
            }

            if (c == '/' && next == '/') {
                inLineComment = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(' ');
                continue;
            }
            if (c == '\'') {
                inChar = true;
                out.append(' ');
                continue;
            }

            out.append(c);
        }

        return out.toString();
    }

    /**
     * The CODE of every file in a package — comments and string literals removed.
     *
     * @param packagePath the package's path under {@code src/main/java}
     * @return a map of file path to its code
     */
    public static java.util.Map<String, String> packageCode(String packagePath) {
        java.util.Map<String, String> code = new java.util.LinkedHashMap<>();
        for (String path : packageSources(packagePath)) {
            code.put(path, stripCommentsAndStrings(readFile(path)));
        }
        return code;
    }

    /**
     * The CODE of every file in a package, with the COMMENTS removed but the STRING LITERALS
     * KEPT.
     *
     * <p><strong>WHY THIS EXISTS SEPARATELY, BECAUSE IT IS NOT THE SAME CHECK.</strong>
     * {@link #packageCode(String)} strips strings as well as comments, and that is the right
     * check for a rule about the module's <em>structure</em> — an import, a call, a type
     * name. But a rule about what the module may <em>read</em> is about a COLUMN NAME, and a
     * column name lives in a string literal: {@code SELECT notify_customer_on_decision FROM
     * client.tenant_settings}. Stripping the strings removes the very thing the rule forbids,
     * so a module that queried the customer switch passed a check written to forbid it.
     *
     * <p><strong>AND WHY KEEPING THE STRINGS IS SAFE HERE.</strong> The prose that legitimately
     * names the forbidden thing lives in COMMENTS — "the notification module does not read
     * {@code notify_bank_on_decision} either" is a sentence in a javadoc block. Removing the
     * comments removes that prose; keeping the strings adds nothing false, because the
     * module's own strings are SQL and messages, and a string that mentions the forbidden
     * name is itself the coupling.
     *
     * @param packagePath the package's path under {@code src/main/java}
     * @return a map of file path to its code, with strings intact
     */
    public static java.util.Map<String, String> packageCodeWithStrings(String packagePath) {
        java.util.Map<String, String> code = new java.util.LinkedHashMap<>();
        for (String path : packageSources(packagePath)) {
            code.put(path, stripComments(readFile(path)));
        }
        return code;
    }

    /**
     * Strips a Java source file's COMMENTS, leaving the code and its string literals.
     *
     * @param source the Java source
     * @return the source with comments replaced by spaces
     */
    public static String stripComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        boolean inLineComment = false;
        boolean inBlockComment = false;
        boolean inString = false;
        boolean inChar = false;
        boolean escaped = false;

        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    out.append(c);
                } else {
                    out.append(' ');
                }
                continue;
            }

            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    out.append("  ");
                    i++;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }

            // A STRING LITERAL IS PRESERVED, and the state machine still tracks it — so a
            // `//` inside a string does not start a comment, and a `"` inside a comment does
            // not end one.
            if (inString) {
                out.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }

            if (inChar) {
                out.append(c);
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }

            if (c == '/' && next == '/') {
                inLineComment = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                out.append("  ");
                i++;
                continue;
            }
            if (c == '"') {
                inString = true;
                out.append(c);
                continue;
            }
            if (c == '\'') {
                inChar = true;
                out.append(c);
                continue;
            }

            out.append(c);
        }

        return out.toString();
    }
}
