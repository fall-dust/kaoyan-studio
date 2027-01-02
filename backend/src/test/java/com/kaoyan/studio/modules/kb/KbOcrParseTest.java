package com.kaoyan.studio.modules.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.sun.net.httpserver.HttpServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 切片 19：OCR 适配器（独立 HTTP 服务）+ 解析管道（图片 / 扫描版 PDF / 部分导入标记）契约测试。 */
class KbOcrParseTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    private String startOcr(AtomicInteger calls, boolean fail) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ocr", ex -> {
            byte[] req = ex.getRequestBody().readAllBytes();
            int n = calls.incrementAndGet();
            if (fail) {
                ex.sendResponseHeaders(500, -1);
                ex.close();
                return;
            }
            // 校验请求形状：必须带 imageBase64 且非空
            String body = new String(req, StandardCharsets.UTF_8);
            String text = body.contains("imageBase64") && body.length() > 40 ? "第" + n + "页识别文本：二叉树中序遍历" : "";
            byte[] out = new ObjectMapper().writeValueAsString(java.util.Map.of("text", text, "engine", "stub")).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 一张最小合法 PNG（1x1 像素）。 */
    private static byte[] png() throws IOException {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(20, 20, java.awt.image.BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** 生成 N 页无文字层的空白 PDF（等价扫描版 PDF 的「几乎没有文字层」形态）。 */
    private static byte[] blankPdf(int pages) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (int i = 0; i < pages; i++) doc.addPage(new PDPage());
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void imageFileIsRecognizedThroughOcrHttpService() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String url = startOcr(calls, false);
        KbParseService parser = new KbParseService();
        parser.configureOcrForTest(new KbOcrService(url, 5000), 50);
        KbParseService.Parsed parsed = parser.parse("题目截图.png", "image/png", png());
        assertTrue(parsed.markdown().contains("第1页识别文本：二叉树中序遍历"), parsed.markdown());
        assertEquals("题目截图", parsed.title());
        assertEquals(1, calls.get());
    }

    @Test
    void imageWithoutOcrConfiguredFailsWithActionableMessage() throws Exception {
        KbParseService parser = new KbParseService();
        // 默认（未注入 OCR）：明确报 400 并提示启动 OCR，而不是静默成功或返回空
        BizException e = assertThrows(BizException.class, () -> parser.parse("图.png", "image/png", png()));
        assertTrue(e.getMessage().contains("OCR"), e.getMessage());
    }

    @Test
    void ocrServiceErrorSurfacesAs503AndDoesNotPretendSuccess() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String url = startOcr(calls, true);
        KbParseService parser = new KbParseService();
        parser.configureOcrForTest(new KbOcrService(url, 5000), 50);
        BizException e = assertThrows(BizException.class, () -> parser.parse("图.jpg", "image/jpeg", png()));
        assertEquals(503, e.getCode());
        assertTrue(e.getMessage().contains("OCR 识别失败"), e.getMessage());
    }

    @Test
    void scannedPdfIsOcrPageByPageWithPageMarkers() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String url = startOcr(calls, false);
        KbParseService parser = new KbParseService();
        parser.configureOcrForTest(new KbOcrService(url, 5000), 50);
        KbParseService.Parsed parsed = parser.parse("扫描讲义.pdf", "application/pdf", blankPdf(2));
        String md = parsed.markdown();
        assertTrue(md.contains("## 第 1 页"), "必须保留页码定位：" + md);
        assertTrue(md.contains("## 第 2 页"), md);
        assertTrue(md.contains("第1页识别文本") && md.contains("第2页识别文本"), "两页都应被 OCR 识别：" + md);
        assertEquals(2, calls.get());
    }

    @Test
    void scannedPdfBeyondMaxPagesIsMarkedPartialWithMissingRange() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        String url = startOcr(calls, false);
        KbParseService parser = new KbParseService();
        parser.configureOcrForTest(new KbOcrService(url, 5000), 1);
        KbParseService.Parsed parsed = parser.parse("长扫描件.pdf", "application/pdf", blankPdf(3));
        String md = parsed.markdown();
        assertTrue(md.contains("部分导入"), "超长不得静默截断后显示完整成功：" + md);
        assertTrue(md.contains("第 2–3 页"), "必须写明缺失页码范围：" + md);
        assertTrue(md.contains("## 第 1 页") && !md.contains("## 第 2 页"));
        assertEquals(1, calls.get(), "只应识别上限内的页数");
    }

    @Test
    void textLayerPdfStillParsesWithoutCallingOcr() throws Exception {
        // 有文字层的 PDF：不触发 OCR（calls 保持 0，且不要求配置 OCR）
        byte[] pdf;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (org.apache.pdfbox.pdmodel.PDPageContentStream cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 14);
                cs.newLineAtOffset(50, 700);
                cs.showText("Data structures and algorithms chapter one.");
                cs.endText();
            }
            doc.save(out);
            pdf = out.toByteArray();
        }
        KbParseService parser = new KbParseService();
        KbParseService.Parsed parsed = parser.parse("book.pdf", "application/pdf", pdf);
        assertTrue(parsed.markdown().contains("Data structures and algorithms"), parsed.markdown());
    }
}
