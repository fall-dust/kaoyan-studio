package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.common.BizException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

/**
 * 知识文档解析：把上传文件统一转成 Markdown 纯文本，供分块与检索使用。
 * - md/txt/csv/json：直读并去 BOM；
 * - html：jsoup 取正文，按块级元素还原标题层级与列表；
 * - pdf：PDFBox 抽文本，清洗纯页码行；
 * - docx：POI 抽段落 + 表格（表格转 Markdown 表格）。
 * 解析失败一律抛 400，由调用方把文档置为 FAILED 并记录 error_msg。
 */
@Service
public class KbParseService {

    public record Parsed(String markdown, String title) {}

    public Parsed parse(String fileName, String mime, byte[] bytes) {
        if (bytes == null || bytes.length == 0) throw new BizException(400, "文件内容为空");
        String name = fileName == null ? "" : fileName.toLowerCase();
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : "";
        String type = ext.isBlank() ? guessExt(mime) : ext;
        String md = switch (type) {
            case "md", "markdown", "txt", "csv", "json", "sql", "yml", "yaml", "log" -> plain(bytes);
            case "html", "htm" -> html(bytes);
            case "pdf" -> pdf(bytes);
            case "docx" -> docx(bytes);
            default -> throw new BizException(400, "暂不支持的文件类型：" + type + "（当前支持 md/txt/csv/json/html/pdf/docx）");
        };
        md = md.replace("\r\n", "\n").replaceAll("\n{4,}", "\n\n\n").trim();
        if (md.isBlank()) throw new BizException(400, "未能从文件中解析出文本内容");
        return new Parsed(md, stripExt(fileName));
    }

    private String guessExt(String mime) {
        if (mime == null) return "";
        String m = mime.toLowerCase();
        if (m.contains("pdf")) return "pdf";
        if (m.contains("word") || m.contains("docx")) return "docx";
        if (m.contains("html")) return "html";
        if (m.contains("json")) return "json";
        if (m.contains("csv")) return "csv";
        if (m.contains("markdown")) return "md";
        if (m.startsWith("text/")) return "txt";
        return "";
    }

    private String stripExt(String fileName) {
        if (fileName == null || fileName.isBlank()) return "未命名文档";
        int dot = fileName.lastIndexOf('.');
        String t = dot > 0 ? fileName.substring(0, dot) : fileName;
        return t.length() > 180 ? t.substring(0, 180) : t;
    }

    private String plain(byte[] bytes) {
        String s = new String(bytes, StandardCharsets.UTF_8);
        return s.startsWith("\uFEFF") ? s.substring(1) : s;
    }

    /** HTML 正文抽取：保留 h1~h6 层级、列表与代码块，去掉脚本样式与导航噪音。 */
    private String html(byte[] bytes) {
        Document doc = Jsoup.parse(new String(bytes, StandardCharsets.UTF_8));
        doc.select("script,style,noscript,nav,footer,header,aside,iframe,form,svg").remove();
        Element body = doc.body() != null ? doc.body() : doc;
        StringBuilder sb = new StringBuilder();
        Elements blocks = body.select("h1,h2,h3,h4,h5,h6,p,li,pre,blockquote,td");
        for (Element el : blocks) {
            String text = el.text().trim();
            if (text.isEmpty()) continue;
            switch (el.tagName()) {
                case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                    int level = Integer.parseInt(el.tagName().substring(1));
                    sb.append("#".repeat(Math.max(1, Math.min(6, level)))).append(' ').append(text).append("\n\n");
                }
                case "li" -> sb.append("- ").append(text).append('\n');
                case "pre" -> sb.append("```\n").append(text).append("\n```\n\n");
                case "blockquote" -> sb.append("> ").append(text).append("\n\n");
                default -> sb.append(text).append("\n\n");
            }
        }
        if (sb.isEmpty()) sb.append(body.text());
        return sb.toString();
    }

    /** PDF 文本抽取：按位置排序，清洗纯页码与空行；扫描版（无文字层）给出可操作提示。 */
    private String pdf(byte[] bytes) {
        try (PDDocument doc = PDDocument.load(new ByteArrayInputStream(bytes))) {
            int pages = doc.getNumberOfPages();
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.setLineSeparator("\n");
            String raw = stripper.getText(doc);
            StringBuilder sb = new StringBuilder();
            for (String line : raw.split("\n")) {
                String t = line.trim();
                if (t.isEmpty()) continue;
                // 纯页码 / 形如 "- 12 -" 的页脚直接丢弃
                if (t.matches("^[-—\\s]*\\d{1,4}[-—\\s]*$")) continue;
                sb.append(t).append('\n');
            }
            String text = sb.toString().trim();
            // 扫描件/纯图片 PDF：PDFBox 抽不到文字层。一期不做 OCR，明确告知用户改用可复制文本的 PDF/Word/Markdown。
            if (text.isBlank() || (pages >= 3 && text.length() < Math.max(40, pages * 2))) {
                throw new BizException(400,
                        "该 PDF 几乎没有可提取的文字层（常见于扫描版教材）。请改用带文字层的 PDF，或上传 Word/Markdown/TXT，或先 OCR 后再导入");
            }
            return text;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(400, "PDF 解析失败：" + e.getMessage());
        }
    }

    /** DOCX 抽取：段落按 Heading 样式转标题，表格转 Markdown 表格。 */
    private String docx(byte[] bytes) {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            StringBuilder sb = new StringBuilder();
            for (var el : doc.getBodyElements()) {
                if (el instanceof XWPFParagraph p) {
                    String text = p.getText() == null ? "" : p.getText().trim();
                    if (text.isEmpty()) continue;
                    String style = p.getStyle() == null ? "" : p.getStyle().toLowerCase();
                    if (style.contains("heading") || style.contains("title")) {
                        int level = 2;
                        String digits = style.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty()) {
                            try { level = Math.max(1, Math.min(6, Integer.parseInt(digits.substring(0, 1)))); } catch (Exception ignored) {}
                        }
                        sb.append("#".repeat(level)).append(' ').append(text).append("\n\n");
                    } else {
                        sb.append(text).append("\n\n");
                    }
                } else if (el instanceof XWPFTable table) {
                    sb.append(tableToMarkdown(table)).append("\n\n");
                }
            }
            return sb.toString();
        } catch (Exception e) {
            throw new BizException(400, "Word 文档解析失败：" + e.getMessage());
        }
    }

    private String tableToMarkdown(XWPFTable table) {
        StringBuilder sb = new StringBuilder();
        boolean headerDone = false;
        for (XWPFTableRow row : table.getRows()) {
            StringBuilder line = new StringBuilder("|");
            for (XWPFTableCell cell : row.getTableCells()) {
                String v = cell.getText() == null ? "" : cell.getText().replace("\n", " ").replace("|", "/").trim();
                line.append(' ').append(v).append(" |");
            }
            sb.append(line).append('\n');
            if (!headerDone) {
                sb.append('|');
                for (int i = 0; i < row.getTableCells().size(); i++) sb.append(" --- |");
                sb.append('\n');
                headerDone = true;
            }
        }
        return sb.toString();
    }
}
