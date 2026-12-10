package com.app.notification;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * EMAIL-01: the plain-text alternative of a rendered e-mail, derived from its HTML so the two can never drift apart.
 * Built for the e-mail templates in {@code templates/} (well-formed Thymeleaf output), not for arbitrary HTML:
 * <ul>
 *   <li>{@code head}, {@code style}, {@code script}, {@code title} and comments are dropped;</li>
 *   <li>an element with a {@code data-text} attribute is replaced by that attribute's value ({@code data-text=""} drops it):
 *       the hidden preheader and decorative tiles are skipped, the code panel reads "Your verification code is 482916";</li>
 *   <li>block elements become line breaks, table cells of one row are separated by two spaces;</li>
 *   <li>a link keeps its address after its label ({@code Reset password: https://...}) unless the label is the address.</li>
 * </ul>
 */
public final class PlainText {

    private static final Pattern TOKEN = Pattern.compile(
            "<!--.*?-->|<![^>]*>|<(/?)([a-zA-Z][a-zA-Z0-9]*)((?:[^>\"']|\"[^\"]*\"|'[^']*')*)>", Pattern.DOTALL);
    private static final Pattern DATA_TEXT = Pattern.compile("\\bdata-text\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern HREF = Pattern.compile("\\bhref\\s*=\\s*\"([^\"]*)\"");
    private static final Pattern ENTITY = Pattern.compile("&(#[0-9]+|#[xX][0-9a-fA-F]+|[a-zA-Z]+);");
    private static final Set<String> DROPPED = Set.of("head", "style", "script", "title");
    private static final Set<String> PARAGRAPH = Set.of("p", "h1", "h2", "h3", "h4", "h5", "h6", "table", "ul", "ol", "hr");
    private static final Set<String> LINE = Set.of("div", "tr", "li", "center", "section", "blockquote");
    private static final Set<String> VOID = Set.of("br", "hr", "img", "meta", "link", "input", "col", "wbr", "area", "base");

    private PlainText() {
    }

    public static String fromHtml(String html) {
        if (html == null || html.isBlank()) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        Deque<String[]> links = new ArrayDeque<>(); // {href, start offset}
        String skipping = null; // the element whose content is skipped
        int skipDepth = 0;
        int last = 0;
        Matcher m = TOKEN.matcher(html);
        while (m.find()) {
            if (skipping == null && m.start() > last) {
                text(out, html.substring(last, m.start()));
            }
            last = m.end();
            String name = m.group(2);
            if (name == null) {
                continue; // comment or doctype
            }
            name = name.toLowerCase(Locale.ROOT);
            boolean closing = !m.group(1).isEmpty();
            String attrs = m.group(3) == null ? "" : m.group(3);
            boolean selfClosing = VOID.contains(name) || attrs.endsWith("/");
            if (skipping != null) {
                if (name.equals(skipping) && !selfClosing) {
                    skipDepth += closing ? -1 : 1;
                    if (skipDepth == 0) {
                        skipping = null;
                    }
                }
                continue;
            }
            if (closing) {
                close(out, name, links);
                continue;
            }
            Matcher dataText = DATA_TEXT.matcher(attrs);
            if (DROPPED.contains(name) || dataText.find()) {
                if (dataText.reset().find() && !dataText.group(1).isBlank()) {
                    out.append("\n\n");
                    text(out, dataText.group(1));
                    out.append("\n\n");
                }
                if (!selfClosing) {
                    skipping = name;
                    skipDepth = 1;
                }
                continue;
            }
            open(out, name, attrs, links);
        }
        if (skipping == null && last < html.length()) {
            text(out, html.substring(last));
        }
        return tidy(out.toString());
    }

    private static void open(StringBuilder out, String name, String attrs, Deque<String[]> links) {
        switch (name) {
            case "br" -> out.append('\n');
            case "td", "th" -> {
                int lineStart = out.lastIndexOf("\n") + 1;
                if (!out.substring(lineStart).isBlank()) {
                    trimTrailingSpaces(out);
                    out.append("  ");
                }
            }
            case "a" -> {
                Matcher href = HREF.matcher(attrs);
                links.push(new String[]{href.find() ? decode(href.group(1)).strip() : "", Integer.toString(out.length())});
            }
            default -> {
                if (PARAGRAPH.contains(name)) {
                    out.append("\n\n");
                } else if (LINE.contains(name)) {
                    out.append('\n');
                }
            }
        }
    }

    private static void close(StringBuilder out, String name, Deque<String[]> links) {
        if (name.equals("a")) {
            if (links.isEmpty()) {
                return;
            }
            String[] link = links.pop();
            String href = link[0];
            String label = out.substring(Math.min(Integer.parseInt(link[1]), out.length())).strip();
            boolean real = href.startsWith("http://") || href.startsWith("https://") || href.startsWith("mailto:");
            if (real && !label.equals(href) && !label.equals(href.replaceFirst("^mailto:", ""))) {
                trimTrailingSpaces(out);
                out.append(label.isEmpty() ? href : ": " + href);
            }
        } else if (PARAGRAPH.contains(name)) {
            out.append("\n\n");
        } else if (LINE.contains(name)) {
            out.append('\n');
        }
    }

    private static void text(StringBuilder out, String raw) {
        String s = decode(raw.replaceAll("\\s+", " "));
        if (s.isEmpty()) {
            return;
        }
        char prev = out.isEmpty() ? '\n' : out.charAt(out.length() - 1);
        if ((prev == ' ' || prev == '\n') && s.charAt(0) == ' ') {
            s = s.substring(1);
        }
        out.append(s);
    }

    private static void trimTrailingSpaces(StringBuilder out) {
        while (!out.isEmpty() && out.charAt(out.length() - 1) == ' ') {
            out.setLength(out.length() - 1);
        }
    }

    /** Trims every line, keeps at most one blank line in a row, drops leading and trailing blank lines. */
    private static String tidy(String s) {
        StringBuilder b = new StringBuilder();
        int blanks = 0;
        for (String line : s.split("\n", -1)) {
            String t = line.strip();
            if (t.isEmpty()) {
                blanks++;
                continue;
            }
            if (!b.isEmpty()) {
                b.append(blanks > 0 ? "\n\n" : "\n");
            }
            b.append(t);
            blanks = 0;
        }
        return b.toString();
    }

    static String decode(String s) {
        if (s.indexOf('&') < 0) {
            return s.replace('\u00a0', ' ');
        }
        Matcher m = ENTITY.matcher(s);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            String e = m.group(1);
            String r;
            if (e.startsWith("#x") || e.startsWith("#X")) {
                r = new String(Character.toChars(Integer.parseInt(e.substring(2), 16)));
            } else if (e.startsWith("#")) {
                r = new String(Character.toChars(Integer.parseInt(e.substring(1))));
            } else {
                r = switch (e) {
                    case "amp" -> "&";
                    case "lt" -> "<";
                    case "gt" -> ">";
                    case "quot" -> "\"";
                    case "apos" -> "'";
                    case "nbsp" -> " ";
                    case "copy" -> "\u00a9";
                    case "middot" -> "\u00b7";
                    case "rarr" -> "\u2192";
                    case "ndash" -> "\u2013";
                    case "mdash" -> "\u2014";
                    case "rsquo" -> "\u2019";
                    case "lsquo" -> "\u2018";
                    case "hellip" -> "\u2026";
                    case "zwnj" -> "";
                    default -> m.group();
                };
            }
            m.appendReplacement(b, Matcher.quoteReplacement(r));
        }
        m.appendTail(b);
        return b.toString().replace('\u00a0', ' ').replace("\u200c", "").replace("\ufe0e", "");
    }
}
