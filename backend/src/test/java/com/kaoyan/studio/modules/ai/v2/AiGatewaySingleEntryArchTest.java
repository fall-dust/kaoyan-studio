package com.kaoyan.studio.modules.ai.v2;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 切片 6 架构守卫（方案 5.1 / 6.1）：AiModelGateway 是模型调用的唯一入口，
 * 业务类不得再直接持有 AiEngine 或调用其模型调用方法；Chat / 精讲 / 每日一句 / 判卷 / 沙盒必须接入网关。
 */
class AiGatewaySingleEntryArchTest {

    private static final Pattern ENGINE_FIELD = Pattern.compile(
            "(?m)^\\s*(?:private|public|protected)?\\s*(?:static\\s+)?(?:final\\s+)?AiEngine\\s+[a-zA-Z_]\\w*\\s*[;=,)]");
    private static final Pattern DIRECT_CALL = Pattern.compile(
            "\\b(engine|aiEngine)\\.(callRich|callRichStream|callGradingJson|callTextWithConfig|callText|callVision|streamChat)\\s*\\(");

    private Path mainRoot() {
        Path root = Path.of("src/main/java");
        if (!Files.isDirectory(root)) root = Path.of("backend/src/main/java");
        assertTrue(Files.isDirectory(root), "找不到主源码目录：" + root.toAbsolutePath());
        return root;
    }

    private final java.util.Set<String> allowed = java.util.Set.of("AiEngine.java", "AiModelGateway.java", "AiServiceProviderHolder.java");

    @Test
    void onlyGatewayHoldsAiEngineOrCallsItDirectly() throws Exception {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> s = Files.walk(mainRoot())) {
            for (Path p : s.filter(f -> f.toString().endsWith(".java")).toList()) {
                String name = p.getFileName().toString();
                if (allowed.contains(name)) continue;
                String src = Files.readString(p, StandardCharsets.UTF_8);
                if (ENGINE_FIELD.matcher(src).find()) violations.add(name + " 仍持有 AiEngine 字段");
                if (DIRECT_CALL.matcher(src).find()) violations.add(name + " 仍直接调用 AiEngine 模型方法");
            }
        }
        assertTrue(violations.isEmpty(), "模型调用必须统一经 AiModelGateway：" + violations);
    }

    @Test
    void legacyChainsAreWiredToGateway() throws Exception {
        Path root = mainRoot();
        Map<String, List<String>> mustContain = Map.of(
                "ChatController.java", List.of("gateway.callText(", "gateway.streamChat("),
                "TutorService.java", List.of("gateway.callStream("),
                "DailyService.java", List.of("gateway.callRich(", "callDailyAi("),
                "AiService.java", List.of("gateway.callText(", "gateway.callGrading("),
                "PromptSandboxRunner.java", List.of("gateway.callRich("));
        for (Map.Entry<String, List<String>> e : mustContain.entrySet()) {
            Path found = null;
            try (Stream<Path> s = Files.walk(root)) {
                found = s.filter(f -> f.getFileName().toString().equals(e.getKey())).findFirst().orElse(null);
            }
            assertNotNull(found, "缺少源文件 " + e.getKey());
            String src = Files.readString(found, StandardCharsets.UTF_8);
            for (String token : e.getValue()) {
                assertTrue(src.contains(token), e.getKey() + " 必须经网关调用（缺少 " + token + "）");
            }
        }
    }
}
