package com.nori.ai.integration.web;

import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Map;

/** 브로커가 기동 시와 계약 닫힘 동안 읽는 호스트 계약 정본(설계 3.1)이다. 판정·조회와 같은 브로커→호스트 자격을 쓴다. */
public final class AiContractController {
    public static final String PATH = "/internal/ai/v1/contract";
    private final AiContractCatalog catalog;
    private final byte[] tokenDigest;

    public AiContractController(AiIntegrationProperties properties, AiContractCatalog catalog) {
        this.catalog = catalog;
        try {
            tokenDigest = properties.gatewayTokenFile() == null ? null
                    : AiInternalQueryController.hash(Files.readString(properties.gatewayTokenFile()).strip());
        } catch (IOException failure) { throw new IllegalStateException("AI 내부 서비스 자격을 읽을 수 없습니다."); }
    }

    public void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setHeader("Cache-Control", "no-store");
        response.setContentType("application/json");
        var authorization = Collections.list(request.getHeaders("Authorization"));
        if (tokenDigest == null || authorization.size() != 1 || !authorization.getFirst().matches("Bearer [^\\s]+")
                || !MessageDigest.isEqual(tokenDigest, AiInternalQueryController.hash(authorization.getFirst().substring(7)))) {
            error(response, 401, "SERVICE_AUTH_INVALID");
            return;
        }
        if (request.getQueryString() != null) {
            error(response, 400, "INPUT_INVALID");
            return;
        }
        response.setStatus(200);
        response.getOutputStream().write(catalog.json());
    }

    private static void error(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.getOutputStream().write(AiInternalQueryController.JSON.writeValueAsBytes(Map.of("error", code)));
    }
}
