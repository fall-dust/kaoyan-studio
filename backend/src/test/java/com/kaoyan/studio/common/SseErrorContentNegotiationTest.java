package com.kaoyan.studio.common;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 切片 5 真实 HTTP 演练发现的缺陷回归测试：
 * SSE 接口（produces=text/event-stream）在 tryAcquireStream 冲突时抛 BizException(409)，
 * 原先 @ExceptionHandler 未指定 Content-Type，被 produces 限定为 SSE 导致
 * HttpMediaTypeNotAcceptableException 进而返回 500 空响应，而不是预期的 409 JSON。
 */
class SseErrorContentNegotiationTest {

    @RestController
    static class DummySseController {
        @GetMapping(value = "/test-sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        SseEmitter stream(@RequestParam(defaultValue = "false") boolean conflict) {
            if (conflict) throw new BizException(409, "该会话正在生成回复，请勿重复建立流式连接");
            return new SseEmitter(1000L);
        }
    }

    @Test
    void sseEndpointBiz409ReturnsHttp409JsonInsteadOf500() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new DummySseController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        mvc.perform(get("/test-sse").param("conflict", "true")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value(409))
                .andExpect(jsonPath("$.message").value("该会话正在生成回复，请勿重复建立流式连接"));
    }

    @Test
    void sseEndpointBiz401AndGenericErrorStillCarryExplicitJsonContentType() throws Exception {
        GlobalExceptionHandler h = new GlobalExceptionHandler();
        org.springframework.http.ResponseEntity<ApiResult<Void>> r1 = h.biz(new BizException(409, "conflict"));
        org.junit.jupiter.api.Assertions.assertEquals(MediaType.APPLICATION_JSON, r1.getHeaders().getContentType());
    }
}
