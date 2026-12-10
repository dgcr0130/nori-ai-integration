package com.nori.ai.integration.api;

import java.util.Objects;

/** 처리기가 있는 업무 도구의 계약 등록이다. 문서 구획은 AiDocumentScopeRegistration으로 등록한다. */
public record AiToolRegistration(String toolId, AiToolContract contract, AiToolHandler handler) {
    public AiToolRegistration {
        if (toolId == null || !toolId.matches("[A-Za-z0-9_.-]{1,128}") || toolId.startsWith("document.")) {
            throw new IllegalArgumentException("도구 등록 ID 형식이 올바르지 않습니다.");
        }
        Objects.requireNonNull(contract, "도구 계약은 필수입니다.");
        Objects.requireNonNull(handler, "도구 처리기는 필수입니다.");
    }

    public static AiToolRegistration of(String toolId, AiToolContract contract, AiToolHandler handler) {
        return new AiToolRegistration(toolId, contract, handler);
    }
}
