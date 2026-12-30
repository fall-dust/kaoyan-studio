package com.kaoyan.studio.modules.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.kaoyan.studio.common.BizException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 判卷 JSON mode 原生通道真实 HTTP 契约测试（本地 HttpServer，不访问外网、不消耗真实密钥）：
 * - 请求开启 response_format=json_object，temperature=0.1，图片带正确 MIME（jpg 不再声明成 png）；
 * - response_format 不被模型支持时剥离该参数但保留全部图片；reasoning_effort/temperature 不支持时只剥离对应参数；
 * - 模型不支持视觉输入时直接抛错不降级丢图；本地图片缺失或路径越界时请求发出前即抛错。
 */
class AiEngineGradingHttpTest {

    @TempDir
    Path uploadDir;

    private HttpServer server;
    private String baseUrl;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> requestBodies = Collections.synchronizedList(new ArrayList<>());
    private final AtomicInteger visionRejectCount = new AtomicInteger(0);

    @BeforeEach
    void setUp() throws Exception {
        // 2x2 JPEG（仅含 JFIF 头的最小文件字节即可验证 base64 与 MIME 声明，不依赖解码）
        Files.write(uploadDir.resolve("photo.jpg"), new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9});
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requestBodies.add(body);
            int status = 200;
            String resp;
            try {
                JsonNode root = mapper.readTree(body);
                boolean hasTemp = root.has("temperature");
                if (root.path("messages").toString().contains("REJECT_VISION") && root.has("response_format")) {
                    status = 400;
                    resp = "{\"error\":{\"message\":\"image_url is not supported for this model\"}}";
                } else if (root.has("response_format") && root.path("messages").toString().contains("REJECT_JSON_MODE")) {
                    // 模拟模型不支持 json_object
                    status = 400;
                    resp = "{\"error\":{\"message\":\"Unsupported parameter response_format\"}}";
                } else if (root.path("messages").toString().contains("REJECT_REASONING") && root.has("reasoning_effort")) {
                    status = 400;
                    resp = "{\"error\":{\"message\":\"unknown field reasoning_effort\"}}";
                } else if (root.path("messages").toString().contains("REJECT_TEMPERATURE") && hasTemp) {
                    status = 400;
                    resp = "{\"error\":{\"message\":\"temperature is not supported for this model\"}}";
                } else {
                    resp = "{\"choices\":[{\"message\":{\"content\":\"{\\\"score\\\":8,\\\"recognizedAnswer\\\":\\\"A\\\"}\"},\"finish_reason\":\"stop\"}]}";
                }
            } catch (Exception e) {
                status = 500;
                resp = "{\"error\":\"bad test\"}";
            }
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    private AiEngine engine() {
        return new AiEngine(org.mockito.Mockito.mock(AiServiceProviderHolder.class), uploadDir.toString());
    }

    private AiEngine.ProviderConfig cfg() {
        return new AiEngine.ProviderConfig(1L, "local", baseUrl, "sk-test-fake", "test-model");
    }

    private AiEngine.RichCallOptions options() {
        return new AiEngine.RichCallOptions(4096, "low", null, 90, 0.1, 0);
    }

    @Test
    void gradingJsonSendsJsonModeTemperatureAndCorrectJpegMime() {
        AiEngine.RichChatResult r = engine().callGradingJson(cfg(), "sys", "判分", List.of("/uploads/photo.jpg"), options());
        assertTrue(r.content().contains("score"));
        assertEquals(1, requestBodies.size(), "正常响应不应多余重试");
        JsonNode req = assertDoesNotThrow(() -> mapper.readTree(requestBodies.get(0)));
        assertEquals("json_object", req.path("response_format").path("type").asText());
        assertEquals(0.1, req.path("temperature").asDouble(), 1e-9);
        assertEquals(4096, req.path("max_tokens").asInt());
        assertEquals("low", req.path("reasoning_effort").asText());
        String contentArr = req.path("messages").get(1).path("content").toString();
        assertTrue(contentArr.contains("data:image/jpeg;base64,"), "jpg 图片必须声明 image/jpeg 而非 image/png: " + contentArr);
    }

    @Test
    void unsupportedJsonModeStripsOnlyResponseFormatAndKeepsImages() {
        // 同时触发 response_format 不支持（第一次 400）；剥离后第二次响应成功
        AiEngine.RichChatResult r = engine().callGradingJson(cfg(), "sys", "判分 REJECT_JSON_MODE", List.of("/uploads/photo.jpg"),
                new AiEngine.RichCallOptions(4096, null, null, 90, 0.1, 0));
        assertTrue(r.content().contains("score"));
        assertEquals(2, requestBodies.size());
        JsonNode second = assertDoesNotThrow(() -> mapper.readTree(requestBodies.get(1)));
        assertFalse(second.has("response_format"), "第二次请求不应再带 response_format");
        String contentArr = second.path("messages").get(1).path("content").toString();
        assertTrue(contentArr.contains("image_url"), "剥离 response_format 后绝不能丢图片: " + contentArr);
    }

    @Test
    void strictVisionNeverDropsImagesOnVisionUnsupportedError() {
        // 模型明确不支持图片 → 必须报错且只发 1 次请求（禁止丢图重试再瞎判）
        BizException ex = assertThrows(BizException.class, () -> engine().callGradingJson(
                cfg(), "sys", "判分 REJECT_VISION", List.of("/uploads/photo.jpg"), options()));
        assertNotNull(ex.getMessage());
        assertEquals(1, requestBodies.size(), "视觉判卷遇视觉不支持不得丢图降级重试");
        assertTrue(requestBodies.get(0).contains("image_url"));
    }

    @Test
    void strictVisionRejectsMissingOrEscapingLocalImagesBeforeHttp() {
        AiEngine engine = engine();
        assertThrows(BizException.class, () -> engine.callGradingJson(
                cfg(), "sys", "判分", List.of("/uploads/missing-not-found.jpg"), options()));
        assertThrows(BizException.class, () -> engine.callGradingJson(
                cfg(), "sys", "判分", List.of("/uploads/../escape.jpg"), options()));
        assertEquals(0, requestBodies.size(), "本地图片不可读时不得发出纯文本请求");
    }

    @Test
    void unsupportedReasoningAndTemperatureParamsAreStrippedButImagesKept() {
        AiEngine.RichChatResult r = engine().callGradingJson(cfg(), "sys", "判分 REJECT_REASONING REJECT_TEMPERATURE", List.of("/uploads/photo.jpg"), options());
        assertTrue(r.content().contains("score"));
        assertEquals(3, requestBodies.size(), "reasoning 与 temperature 各剥离一次，第 3 次正常成功");
        String last = requestBodies.get(requestBodies.size() - 1);
        assertFalse(last.contains("\"temperature\""), "temperature 400 后应剥离 temperature");
        assertFalse(last.contains("\"reasoning_effort\""), "reasoning_effort 400 后应剥离 reasoning_effort");
        assertTrue(last.contains("\"response_format\""), "未拒绝 JSON mode 时保留 response_format");
        assertTrue(last.contains("image_url"), "参数剥离全程必须保留图片");
    }
}
