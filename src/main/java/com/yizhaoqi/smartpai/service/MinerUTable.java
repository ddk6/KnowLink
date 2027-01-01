package com.yizhaoqi.smartpai.service;

import org.springframework.web.util.HtmlUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** MinerU flat HTML tables. Unsupported layouts fall back to the original table. */
record MinerUTable(String header, List<String> rows) {
    private static final Pattern ROW = Pattern.compile("(?is)<tr\\b[^>]*>(.*?)</tr\\s*>");
    private static final Pattern CELL = Pattern.compile("(?is)<(th|td)\\b([^>]*)>(.*?)</\\1\\s*>");
    private static final Pattern ROWSPAN = Pattern.compile("(?i)\\browspan\\s*=\\s*['\"]?(\\d+)");
    private static final Pattern COLSPAN = Pattern.compile("(?i)\\bcolspan\\s*=\\s*['\"]?(\\d+)");
    private static final Pattern THEAD_END = Pattern.compile("(?i)</thead\\s*>");
    private static final int MAX_COLUMNS = 128;
    private static final int MAX_EXTRA_CHARS = 128 * 1024;

    private record Span(String value, int endRow) {}

    static MinerUTable parse(String html) {
        var unsupported = new MinerUTable("", List.of());
        Matcher head = THEAD_END.matcher(html);
        int headEnd = head.find() ? head.start() : -1;
        Matcher rows = ROW.matcher(html);
        List<String> lines = new ArrayList<>();
        Map<Integer, Span> carry = new HashMap<>();
        int headers = 0;
        int extraChars = 0;
        while (rows.find()) {
            Matcher cells = CELL.matcher(rows.group(1));
            if (rows.group(1).toLowerCase(java.util.Locale.ROOT).contains("<tr")) return unsupported;
            List<String> values = new ArrayList<>();
            boolean allHeaders = true;
            int row = lines.size();
            while (cells.find()) {
                allHeaders &= cells.group(1).equalsIgnoreCase("th");
                int height = span(ROWSPAN, cells.group(2));
                int width = span(COLSPAN, cells.group(2));
                if (height < 1 || width < 1) return unsupported;
                String value = HtmlUtils.htmlUnescape(cells.group(3).replaceAll("<[^>]+>", ""))
                        .replaceAll("[\\s\\u00a0]+", " ").strip();
                for (int j = 0; j < width; j++) {
                    while (carry.containsKey(values.size())) {
                        String inherited = carry.get(values.size()).value();
                        extraChars += inherited.length() + 3;
                        if (extraChars > MAX_EXTRA_CHARS) return unsupported;
                        values.add(inherited);
                    }
                    if (values.size() >= MAX_COLUMNS) return unsupported;
                    if (j > 0) extraChars += value.length() + 3;
                    if (extraChars > MAX_EXTRA_CHARS) return unsupported;
                    if (height > 1) carry.put(values.size(), new Span(value, row + height));
                    values.add(value);
                }
            }
            while (carry.containsKey(values.size())) {
                String inherited = carry.get(values.size()).value();
                extraChars += inherited.length() + 3;
                if (extraChars > MAX_EXTRA_CHARS) return unsupported;
                values.add(inherited);
            }
            carry.values().removeIf(s -> s.endRow() <= row + 1);
            if (values.isEmpty()) continue;
            if (row == headers && (headEnd >= 0 ? rows.start() < headEnd : allHeaders)) headers++;
            lines.add(String.join(" | ", values));
        }
        if (lines.size() < 2 || headers == lines.size()) return unsupported;
        headers = Math.max(1, headers);
        return new MinerUTable(String.join("\n", lines.subList(0, headers)), lines.subList(headers, lines.size()));
    }

    private static int span(Pattern attribute, String attributes) {
        Matcher m = attribute.matcher(attributes);
        if (!m.find()) return 1;
        return m.group(1).length() > 4 ? -1 : Integer.parseInt(m.group(1));
    }
}
