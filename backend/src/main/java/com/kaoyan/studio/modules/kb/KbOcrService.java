package com.kaoyan.studio.modules.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * OCR 适配器（方案 9.7，切片 19/21）：对接本机独立 OCR 服务（{@code tools/kb/ocr_server.py}，RapidOCR ONNX Runtime，默认 8091 端口）。
 *
 * <p>配置 {@code kaoyan.kb.ocr.url} 启用（默认留空=未配置，图片与扫描版 PDF 导入会明确提示需先配置 OCR，
 * 不会静默返回空文本或假装成功）。图片 base64 走本机 HTTP，不落盘、不外发。</p>
 *
 * <p>切片 21 起：OCR 服务返回识别行坐标 {@code box}，本类按坐标做版面重建——同基线行合并、段落按行间距分段、
 * 列间大间距连续多行还原为 Markdown 表格、独立数学表达式用 {@code $$} 块标记；无坐标时安全回落纯文本。</p>
 */
@Service
public class KbOcrService {
    private static final Logger log = LoggerFactory.getLogger(KbOcrService.class);

    private final String baseUrl;
    private final int timeoutMs;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    public KbOcrService(@Value("${kaoyan.kb.ocr.url:}") String url,
                        @Value("${kaoyan.kb.ocr.timeout-ms:120000}") int timeoutMs) {
        String u = url == null ? "" : url.trim();
        this.baseUrl = u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : 120000;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.min(3000, this.timeoutMs))).build();
    }

    /** 是否已配置 OCR 服务地址。 */
    public boolean enabled() {
        return !baseUrl.isBlank();
    }

    public String engine() {
        return "rapidocr-onnxruntime";
    }

    public record OcrResult(String text, String layout) {}

    /**
     * 识别一张图片（PNG/JPG 等字节）返回纯文本（按识别行换行）。
     * 未启用、超时、非 200、返回错误都抛 {@link OcrUnavailableException}。
     */
    public String recognize(byte[] imageBytes) {
        return recognizeResult(imageBytes).text();
    }

    /** 识别一张图片并返回经版面重建的结构化文本（段落/表格/公式块）；无坐标时等同纯文本。 */
    public String recognizeStructured(byte[] imageBytes) {
        return recognizeResult(imageBytes).layout();
    }

    public OcrResult recognizeResult(byte[] imageBytes) {
        if (!enabled()) throw new OcrUnavailableException("未配置 OCR 服务（kaoyan.kb.ocr.url）");
        if (imageBytes == null || imageBytes.length == 0) throw new OcrUnavailableException("图片内容为空");
        // 整页教材扫描件在 CPU RapidOCR 上可能需要 20–60 秒；默认超时 120 秒，并对网络层超时重试一次
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return recognizeOnce(imageBytes);
            } catch (OcrUnavailableException e) {
                last = e;
            } catch (java.net.http.HttpTimeoutException e) {
                last = new OcrUnavailableException("OCR 服务不可用：HttpTimeoutException");
            } catch (java.io.IOException e) {
                last = new OcrUnavailableException("OCR 服务不可用：" + e.getClass().getSimpleName());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new OcrUnavailableException("OCR 识别被中断");
            } catch (Exception e) {
                throw new OcrUnavailableException("OCR 服务不可用：" + e.getClass().getSimpleName());
            }
            if (attempt == 1) {
                try { Thread.sleep(800); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
            }
        }
        throw last != null ? last : new OcrUnavailableException("OCR 服务不可用");
    }

    private OcrResult recognizeOnce(byte[] imageBytes) throws Exception {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("imageBase64", Base64.getEncoder().encodeToString(imageBytes));
            long started = System.currentTimeMillis();
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/ocr"))
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new OcrUnavailableException("OCR 服务返回 " + resp.statusCode());
            }
            JsonNode root = mapper.readTree(resp.body());
            String text = root.path("text").asText("");
            String layout = formatOcrLayout(root.path("lines"), text);
            log.debug("OCR 识别完成 bytes={} chars={} layoutChars={} elapsedMs={}", imageBytes.length, text.length(),
                    layout.length(), System.currentTimeMillis() - started);
            return new OcrResult(text, layout);
        } catch (OcrUnavailableException e) {
            throw e;
        } catch (java.net.http.HttpTimeoutException e) {
            throw e;
        } catch (java.io.IOException e) {
            throw e;
        }
    }

    // ===== 版面重建（切片 21） =====

    private record Box(double minX, double minY, double maxX, double maxY) {
        double height() { return Math.max(1.0, maxY - minY); }
        double centerY() { return (minY + maxY) / 2.0; }
        double width() { return Math.max(0.0, maxX - minX); }
    }

    private record OcrLine(String text, Box box) {}

    private static final class Row {
        final List<OcrLine> cells = new ArrayList<>();
        double minY = Double.MAX_VALUE;
        double maxY = -Double.MAX_VALUE;
        double avgHeight = 1.0;

        void add(OcrLine l) {
            cells.add(l);
            minY = Math.min(minY, l.box().minY());
            maxY = Math.max(maxY, l.box().maxY());
            double sum = 0;
            for (OcrLine c : cells) sum += c.box().height();
            avgHeight = sum / cells.size();
        }
        double centerY() { return (minY + maxY) / 2.0; }
    }

    /**
     * 按 OCR 行坐标做版面重建：同基线合并成行 → 列间距大的连续多行还原为 Markdown 表格 →
     * 普通行按行间距合并段落 → 独立数学表达式用 $$ 块标记。
     * 行列表缺失或全部无坐标时安全回落 {@code fallbackText}。
     */
    public static String formatOcrLayout(JsonNode lines, String fallbackText) {
        List<OcrLine> parsed = new ArrayList<>();
        boolean anyBox = false;
        int plainLines = 0;
        if (lines != null && lines.isArray()) {
            for (JsonNode n : lines) {
                String t = n.path("text").asText("").trim();
                if (t.isEmpty()) continue;
                plainLines++;
                Box b = parseBox(n.path("box"));
                if (b != null) {
                    anyBox = true;
                    parsed.add(new OcrLine(t, b));
                }
            }
        }
        if (!anyBox || parsed.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            if (lines != null && lines.isArray()) {
                for (JsonNode n : lines) {
                    String t = n.path("text").asText("").trim();
                    if (!t.isEmpty()) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(t);
                    }
                }
            }
            if (sb.length() > 0) return sb.toString();
            return fallbackText == null ? "" : fallbackText.trim();
        }

        // 1) 按垂直重叠聚合同行
        List<Row> rows = new ArrayList<>();
        parsed.sort(Comparator.comparingDouble(l -> l.box().centerY()));
        for (OcrLine l : parsed) {
            Row best = null;
            double bestOverlap = 0;
            for (Row r : rows) {
                double overlap = Math.min(r.maxY, l.box().maxY()) - Math.max(r.minY, l.box().minY());
                double denom = Math.min(r.avgHeight, l.box().height());
                double ratio = overlap / Math.max(1.0, denom);
                if (ratio >= 0.45 || Math.abs(r.centerY() - l.box().centerY()) <= 0.45 * denom) {
                    if (ratio > bestOverlap) {
                        bestOverlap = ratio;
                        best = r;
                    }
                }
            }
            if (best == null) {
                Row r = new Row();
                r.add(l);
                rows.add(r);
            } else {
                best.add(l);
            }
        }
        rows.sort(Comparator.comparingDouble(Row::centerY));
        for (Row r : rows) r.cells.sort(Comparator.comparingDouble(c -> c.box().minX()));

        // 2) 逐行渲染：识别表格带、段落、公式块
        StringBuilder out = new StringBuilder();
        StringBuilder para = new StringBuilder();
        double prevRowBottom = Double.NaN;
        double prevRowHeight = 1.0;
        List<List<String>> tableRows = new ArrayList<>();
        double tableLastBottom = Double.NaN;
        double tableHeight = 1.0;

        for (Row row : rows) {
            boolean multiCell = row.cells.size() >= 2 && hasLargeColumnGap(row);
            double gapFromPrev = Double.isNaN(prevRowBottom) ? Double.MAX_VALUE : row.minY - prevRowBottom;

            if (multiCell) {
                flushParagraph(out, para);
                if (!tableRows.isEmpty() && !Double.isNaN(tableLastBottom) && gapFromPrev > tableHeight * 2.2) {
                    renderTable(out, tableRows);
                    tableRows = new ArrayList<>();
                }
                List<String> cells = new ArrayList<>();
                for (OcrLine c : row.cells) cells.add(c.text());
                tableRows.add(cells);
                tableLastBottom = row.maxY;
                tableHeight = Math.max(tableHeight, row.avgHeight);
                prevRowBottom = row.maxY;
                prevRowHeight = row.avgHeight;
                continue;
            }

            if (!tableRows.isEmpty()) {
                renderTable(out, tableRows);
                tableRows = new ArrayList<>();
                tableLastBottom = Double.NaN;
            }

            String text = row.cells.isEmpty() ? "" : row.cells.get(0).text();
            if (text.isBlank()) continue;
            if (isFormulaLine(text)) {
                flushParagraph(out, para);
                if (out.length() > 0) out.append("\n\n");
                out.append("$$\n").append(text.trim()).append("\n$$");
            } else {
                boolean newPara = para.length() > 0 && gapFromPrev > Math.max(prevRowHeight, row.avgHeight) * 0.85;
                if (newPara) flushParagraph(out, para);
                appendParagraphText(para, text);
            }
            prevRowBottom = row.maxY;
            prevRowHeight = row.avgHeight;
        }
        if (!tableRows.isEmpty()) renderTable(out, tableRows);
        flushParagraph(out, para);
        return out.toString().trim();
    }

    private static Box parseBox(JsonNode box) {
        if (box == null || !box.isArray() || box.size() < 4) return null;
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        int pts = 0;
        for (JsonNode p : box) {
            if (p == null || !p.isArray() || p.size() < 2) continue;
            double x = p.get(0).asDouble(Double.NaN);
            double y = p.get(1).asDouble(Double.NaN);
            if (Double.isNaN(x) || Double.isNaN(y)) continue;
            minX = Math.min(minX, x);
            minY = Math.min(minY, y);
            maxX = Math.max(maxX, x);
            maxY = Math.max(maxY, y);
            pts++;
        }
        if (pts < 4 || minX > maxX || minY > maxY) return null;
        return new Box(minX, minY, maxX, maxY);
    }

    private static boolean hasLargeColumnGap(Row row) {
        double threshold = Math.max(12.0, row.avgHeight * 1.2);
        for (int i = 1; i < row.cells.size(); i++) {
            double gap = row.cells.get(i).box().minX() - row.cells.get(i - 1).box().maxX();
            if (gap >= threshold) return true;
        }
        return false;
    }

    private static void renderTable(StringBuilder out, List<List<String>> rows) {
        if (rows.isEmpty()) return;
        int cols = 0;
        for (List<String> r : rows) cols = Math.max(cols, r.size());
        if (cols < 2) return;
        if (out.length() > 0) out.append("\n\n");
        if (rows.size() == 1) {
            out.append(String.join("  |  ", rows.get(0).stream().map(KbOcrService::escapeCell).toList()));
            return;
        }
        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            out.append("|");
            for (int c = 0; c < cols; c++) {
                String v = c < row.size() ? escapeCell(row.get(c)) : "";
                out.append(' ').append(v).append(" |");
            }
            out.append('\n');
            if (r == 0) {
                out.append("|");
                for (int c = 0; c < cols; c++) out.append(" --- |");
                out.append('\n');
            }
        }
        // 去掉 renderTable 末尾换行，flush 时统一补分隔
        if (out.length() > 0 && out.charAt(out.length() - 1) == '\n') out.setLength(out.length() - 1);
    }

    private static String escapeCell(String s) {
        return s == null ? "" : s.replace("|", "\\|").replace("\n", " ").trim();
    }

    private static void flushParagraph(StringBuilder out, StringBuilder para) {
        if (para.length() == 0) return;
        if (out.length() > 0) out.append("\n\n");
        out.append(para);
        para.setLength(0);
    }

    private static void appendParagraphText(StringBuilder para, String text) {
        if (para.length() == 0) {
            para.append(text);
            return;
        }
        char prev = para.charAt(para.length() - 1);
        char next = text.charAt(0);
        boolean cjkPrev = prev >= 0x4E00 && prev <= 0x9FFF;
        boolean cjkNext = next >= 0x4E00 && next <= 0x9FFF;
        boolean asciiWordPrev = Character.isLetterOrDigit(prev) && prev < 128;
        boolean asciiWordNext = Character.isLetterOrDigit(next) && next < 128;
        if (asciiWordPrev && asciiWordNext) para.append(' ');
        else if (!cjkPrev && !cjkNext && prev != '-' && next != ',') para.append(' ');
        para.append(text);
    }

    private static final String MATH_CHARS = "=+-*/^<>≤≥≠≈±×÷∑∏∫√∞πθαβγλμσΔ∂∈⊂∪∩→⇒()[]{}|_";

    /** 独立公式行判断：中文极少、含明确数学关系符或求和/积分/根号，且不是长英文句子。 */
    static boolean isFormulaLine(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.length() < 3 || s.length() > 120) return false;
        int cjk = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0x4E00 && ch <= 0x9FFF) cjk++;
        }
        if (cjk > 2) return false;
        if (s.matches(".*\\\\[a-zA-Z]+.*")) return true;
        boolean strong = s.contains("=") || s.contains("≤") || s.contains("≥") || s.contains("≠")
                || s.contains("≈") || s.contains("∑") || s.contains("∫") || s.contains("√") || s.contains("∞")
                || s.contains("⇒") || s.contains("→");
        if (!strong) return false;
        int math = 0, other = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (MATH_CHARS.indexOf(ch) >= 0) math++;
            else if (Character.isLetterOrDigit(ch) || ch == '.' || ch == ',' || ch == ' ' || ch == '\'') other++;
            else return false;
        }
        // 数学符号密度足够，或形如 "x = 1" 的短等式
        return math >= 1 && (math * 4 >= Math.max(1, other) || s.matches("^[A-Za-zα-ωΑ-Ω0-9]+\\s*[=<>≤≥]\\s*.+$"));
    }

    public static class OcrUnavailableException extends RuntimeException {
        public OcrUnavailableException(String message) {
            super(message);
        }
    }
}
