package com.nori.ai.integration.api;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/** 브로커와 바이트 단위로 같은 지문을 계산하는 도구·문서 구획 계약이다. */
public record AiToolContract(String inputSchema, String outputSchema, Set<String> requiredPermissions) {
    public AiToolContract {
        if (inputSchema == null || !inputSchema.matches("[A-Za-z0-9_:.,-]{1,4096}")
                || outputSchema == null || !outputSchema.matches("[A-Za-z0-9_:.,-]{1,4096}")) {
            throw new IllegalArgumentException("도구 계약 스키마 형식이 올바르지 않습니다.");
        }
        requiredPermissions = Set.copyOf(requiredPermissions);
        if (requiredPermissions.stream().anyMatch(code -> !code.matches("[A-Z0-9_]{1,64}"))) {
            throw new IllegalArgumentException("도구 계약 권한 코드 형식이 올바르지 않습니다.");
        }
        // 권한 없는 계약은 요청자 자신의 정보만 읽는 self.v1에만 허용한다(브로커 등록 검증과 같은 규칙).
        if (requiredPermissions.isEmpty() && !inputSchema.equals("self.v1")) {
            throw new IllegalArgumentException("필수 권한이 없는 계약은 self.v1 입력만 허용합니다.");
        }
    }

    public String digest(String toolId) {
        return AiAccessDecisionProvider.digestOf(String.join("\n", toolId, inputSchema, outputSchema,
                String.join(",", requiredPermissions.stream().sorted().toList())).getBytes(StandardCharsets.UTF_8));
    }
}
