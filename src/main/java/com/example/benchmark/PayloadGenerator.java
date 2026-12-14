package com.example.benchmark;

import java.nio.charset.StandardCharsets;

/**
 * Generates deterministic, valid SQL Server {@code XML} and {@code JSON} payloads
 * sized to exact target byte lengths.
 */
public final class PayloadGenerator {

    private static final String LOREM =
            "Streaming XML and native SQL Server 2025 JSON over TDS PLP without full buffering. ";

    private PayloadGenerator() {
    }

    /**
     * Generates a valid UTF-8 XML document of approximately {@code targetBytes}.
     * Root element is {@code <catalog>} so {@code /documents/{id}/xml/info} XQuery works cleanly.
     */
    public static byte[] generateXml(int targetBytes, String tag) {
        StringBuilder sb = new StringBuilder(targetBytes + 256);
        sb.append("<catalog tag=\"").append(tag).append("\">");
        String closing = "</catalog>";
        int seq = 1;
        while (sb.length() + closing.length() < targetBytes) {
            sb.append("<book id=\"").append(seq).append("\">")
                    .append("<title>TDS Book ").append(seq).append("</title>")
                    .append("<summary>").append(LOREM).append("entry-").append(seq).append("</summary>")
                    .append("</book>");
            seq++;
        }
        sb.append(closing);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Generates a valid UTF-8 JSON document of approximately {@code targetBytes}.
     * Top-level includes {@code "author":"Karl"} so {@code /documents/{id}/json/value?path=$.author} works cleanly.
     */
    public static byte[] generateJson(int targetBytes, String tag) {
        StringBuilder sb = new StringBuilder(targetBytes + 256);
        sb.append("{\"author\":\"Karl\",\"year\":2026,\"tag\":\"").append(tag).append("\",\"items\":[");
        String closing = "]}";
        int seq = 1;
        while (sb.length() + closing.length() < targetBytes) {
            if (seq > 1) {
                sb.append(',');
            }
            sb.append("{\"id\":").append(seq)
                    .append(",\"name\":\"item-").append(seq).append('"')
                    .append(",\"note\":\"").append(LOREM).append("entry-").append(seq).append("\"}");
            seq++;
        }
        sb.append(closing);
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }
}
