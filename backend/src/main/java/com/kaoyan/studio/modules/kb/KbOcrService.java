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
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OCR 适配器（方案 9.7，切片 19）：对接本机独立 OCR 服务（{@code tools/kb/ocr_server.py}，RapidOCR ONNX Runtime，默认 8091 端口）。
 *
 * <p>配置 {@code kaoyan.kb.ocr.url} 启用（默认留空=未配置，图片与扫描版 PDF 导入会明确提示需先配置 OCR，
 * 不会静默返回空文本或假装成功）。图片 base64 走本机 HTTP，不落盘、不外发。</p>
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
                        @Value("${kaoyan.kb.ocr.timeout-ms:20000}") int timeoutMs) {
        String u = url == null ? "" : url.trim();
        this.baseUrl = u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : 20000;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.min(3000, this.timeoutMs))).build();
    }

    /** 是否已配置 OCR 服务地址。 */
    public boolean enabled() {
        return !baseUrl.isBlank();
    }

    public String engine() {
        return "rapidocr-onnxruntime";
    }

    /**
     * 识别一张图片（PNG/JPG 等字节）返回纯文本（按识别行换行）。
     * 未启用、超时、非 200、返回错误都抛 {@link OcrUnavailableException}。
     */
    public String recognize(byte[] imageBytes) {
        if (!enabled()) throw new OcrUnavailableException("未配置 OCR 服务（kaoyan.kb.ocr.url）");
        if (imageBytes == null || imageBytes.length == 0) throw new OcrUnavailableException("图片内容为空");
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
            log.debug("OCR 识别完成 bytes={} chars={} elapsedMs={}", imageBytes.length, text.length(),
                    System.currentTimeMillis() - started);
            return text;
        } catch (OcrUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new OcrUnavailableException("OCR 服务不可用：" + e.getClass().getSimpleName());
        }
    }

    public static class OcrUnavailableException extends RuntimeException {
        public OcrUnavailableException(String message) {
            super(message);
        }
    }
}
