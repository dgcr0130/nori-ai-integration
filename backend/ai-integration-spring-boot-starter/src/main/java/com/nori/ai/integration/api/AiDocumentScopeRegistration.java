package com.nori.ai.integration.api;

import java.util.Objects;

/** 처리기 없이 판정만 받는 문서 구획의 계약 등록이다. */
public record AiDocumentScopeRegistration(String toolId, AiToolContract contract) {
    public AiDocumentScopeRegistration {
        if (toolId == null || !toolId.matches("[A-Za-z0-9_.-]{1,128}") || !toolId.startsWith("document.")) {
            throw new IllegalArgumentException("문서 구획 ID는 document.으로 시작해야 합니다.");
        }
        Objects.requireNonNull(contract, "문서 구획 계약은 필수입니다.");
        if (contract.requiredPermissions().isEmpty()) {
            throw new IllegalArgumentException("문서 구획에는 필수 권한이 있어야 합니다.");
        }
    }
}
