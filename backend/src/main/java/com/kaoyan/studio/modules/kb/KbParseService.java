package com.kaoyan.studio.modules.kb;

import com.kaoyan.studio.common.BizException;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 知识文档解析：把上传文件统一转成 Markdown 纯文本，供分块与检索使用。
 * - md/txt/csv/json：直读并去 BOM；
 * - html：jsoup 取正文，按块级元素还原标题层级与列表；
 * - pdf：PDFBox 抽文本，清洗纯页码行；扫描版（几乎没有文字层）逐页渲染后走 OCR，
 *   每页保留「## 第 N 页」定位标记；超过上限的页不静默截断，文首写明「部分导入」与缺失范围；
 * - png/jpg/jpeg/webp/bmp：走 OCR 适配器（{@link KbOcrService}）；
 * - docx：POI 抽段落 + 表格（表格转 Markdown 表格）。
 * 解析失败一律抛 400，由调用方把文档置为 FAILED 并记录 error_msg。
 */
@Service
public class KbParseService {

    public record Parsed(String markdown, String title) {}

    /** OCR 适配器（切片 19）：setter 注入，纯单测 new KbParseService() 时为空 → 图片/扫描 PDF 明确报错。 */
    private KbOcrService ocr;

    /** 扫描版 PDF 最多 OCR 的页数（超过部分标记为未识别，不静默截断）。 */
    @Value("${kaoyan.kb.ocr.max-pages:300}")
    private int maxOcrPages = 300;

    /** OCR 适配器是否已配置（启动恢复时用它决定是否重试修复前因 OCR 缺失失败的上传文档）。 */
    public boolean ocrEnabled() {
        return ocr != null && ocr.enabled();
    }

    @Value("${kaoyan.kb.ocr.pdf-dpi:150}")
    private int ocrDpi = 150;

    @Autowired(required = false)
    public void setOcr(KbOcrService ocr) {
        this.ocr = ocr;
    }

    /** 供单测注入 OCR 与页数上限。 */
    public void configureOcrForTest(KbOcrService ocr, int maxOcrPages) {
        this.ocr = ocr;
        this.maxOcrPages = maxOcrPages;
    }

    public Parsed parse(String fileName, String mime, byte[] bytes) {
        if (bytes == null || bytes.length == 0) throw new BizException(400, "文件内容为空");
        String name = fileName == null ? "" : fileName.toLowerCase();
        String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1) : "";
        String type = ext.isBlank() ? guessExt(mime) : ext;
        String md = switch (type) {
            case "md", "markdown", "txt", "csv", "json", "sql", "yml", "yaml", "log" -> plain(bytes);
            case "html", "htm" -> html(bytes);
            case "pdf" -> pdf(bytes);
            case "png", "jpg", "jpeg", "webp", "bmp" -> image(bytes);
            case "docx" -> docx(bytes);
            default -> throw new BizException(400, "暂不支持的文件类型：" + type + "（当前支持 md/txt/csv/json/html/pdf/docx/png/jpg/jpeg/webp/bmp）");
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
        if (m.contains("png")) return "png";
        if (m.contains("jpeg") || m.contains("jpg")) return "jpg";
        if (m.contains("webp")) return "webp";
        if (m.contains("bmp")) return "bmp";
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
            // 切片 20：文字层 PDF 也逐页抽取并保留「## 第 N 页」定位，便于引用定位到页
            java.util.List<String> pageTexts = new java.util.ArrayList<>();
            int totalChars = 0;
            for (int p = 1; p <= pages; p++) {
                stripper.setStartPage(p);
                stripper.setEndPage(p);
                String raw = stripper.getText(doc);
                StringBuilder sb = new StringBuilder();
                for (String line : raw.split("\n")) {
                    String t = line.trim();
                    if (t.isEmpty()) continue;
                    // 纯页码 / 形如 "- 12 -" 的页脚直接丢弃
                    if (t.matches("^[-—\\s]*\\d{1,4}[-—\\s]*$")) continue;
                    sb.append(t).append('\n');
                }
                String pt = sb.toString().trim();
                pageTexts.add(pt);
                totalChars += pt.length();
            }
            // 扫描件/纯图片 PDF：PDFBox 抽不到文字层 → 逐页渲染后走 OCR（切片 19）
            if (totalChars == 0 || (pages >= 3 && totalChars < Math.max(40, pages * 2))) {
                return ocrPdf(doc, pages);
            }
            StringBuilder out = new StringBuilder();
            for (int p = 1; p <= pages; p++) {
                String pt = pageTexts.get(p - 1);
                if (pt.isBlank()) continue;
                out.append("## 第 ").append(p).append(" 页\n\n").append(pt).append("\n\n");
            }
            return out.toString().trim();
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException(400, "PDF 解析失败：" + e.getMessage());
        }
    }

    /** 图片文件：直接交给 OCR 服务识别成文本。 */
    private String image(byte[] bytes) {
        String text = ocrRecognize(bytes, "图片");
        if (text == null || text.isBlank()) throw new BizException(400, "图片未识别出文字（请确认图片清晰、文字方向正常）");
        return text;
    }

    /**
     * 扫描版 PDF：逐页渲染为 PNG 后走 OCR，每页生成「## 第 N 页」定位标记。
     * 超过 maxOcrPages 的页不识别，并在文首明确标注「部分导入」与缺失页码范围（不静默截断后假装完整成功）。
     */
    private String ocrPdf(PDDocument doc, int pages) {
        if (ocr == null || !ocr.enabled()) {
            throw new BizException(400,
                    "该 PDF 几乎没有可提取的文字层（常见于扫描版教材），当前未启用 OCR 服务（kaoyan.kb.ocr.url）。"
                            + "请先启动本地 OCR 服务（tools/kb/start-kb-services.ps1），或改用带文字层的 PDF/Word/Markdown/TXT");
        }
        int limit = Math.max(1, maxOcrPages);
        int recognized = Math.min(pages, limit);
        PDFRenderer renderer = new PDFRenderer(doc);
        StringBuilder sb = new StringBuilder();
        java.util.List<Integer> failedPages = new java.util.ArrayList<>();
        for (int i = 0; i < recognized; i++) {
            String pageText;
            try {
                BufferedImage img = renderer.renderImageWithDPI(i, Math.max(72, ocrDpi), ImageType.RGB);
                pageText = ocrRecognize(png(img), "扫描版 PDF 第 " + (i + 1) + " 页");
            } catch (BizException e) {
                throw e;
            } catch (Exception e) {
                pageText = "";
            }
            if (pageText == null || pageText.isBlank()) {
                failedPages.add(i + 1);
                sb.append("## 第 ").append(i + 1).append(" 页\n\n（该页未识别出文字）\n\n");
            } else {
                sb.append("## 第 ").append(i + 1).append(" 页\n\n").append(pageText.trim()).append("\n\n");
            }
        }
        StringBuilder note = new StringBuilder();
        if (pages > limit) {
            note.append("> 部分导入：本 PDF 共 ").append(pages).append(" 页，OCR 仅识别第 1–").append(limit)
                    .append(" 页；未识别范围：第 ").append(limit + 1).append("–").append(pages).append(" 页。\n\n");
        }
        if (!failedPages.isEmpty()) {
            note.append("> 部分导入：第 ").append(failedPages).append(" 页未识别出文字。\n\n");
        }
        String body = sb.toString().trim();
        if (body.isBlank() || (pages > 0 && failedPages.size() == recognized)) {
            throw new BizException(400, "扫描版 PDF 未能识别出任何文字，请检查扫描清晰度或改用文本文件导入");
        }
        return note + body;
    }

    private String ocrRecognize(byte[] imageBytes, String what) {
        if (ocr == null || !ocr.enabled()) {
            throw new BizException(400, "当前未启用 OCR 服务（kaoyan.kb.ocr.url），暂不能识别" + what
                    + "。请先启动本地 OCR 服务（tools/kb/start-kb-services.ps1），或改用文本文件导入");
        }
        try {
            // 切片 21：优先用 OCR 行坐标重建段落/表格/公式版面；服务未返回坐标时回落纯文本
            return ocr.recognizeStructured(imageBytes);
        } catch (KbOcrService.OcrUnavailableException e) {
            throw new BizException(503, what + " OCR 识别失败：" + e.getMessage() + "。请稍后重试或改用文本文件导入");
        }
    }

    private static byte[] png(BufferedImage img) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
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
