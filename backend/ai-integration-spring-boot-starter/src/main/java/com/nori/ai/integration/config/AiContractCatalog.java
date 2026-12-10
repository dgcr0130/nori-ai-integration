package com.nori.ai.integration.config;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolRegistration;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import tools.jackson.databind.json.JsonMapper;

/**
 * 호스트 계약의 정본이다. 업무 도구·문서 구획 등록과 검토 권한으로 계약 지문, 위임 권한 표, 계약 응답 바이트를 계산한다.
 * 브로커의 contract_digest·canonical_json과 바이트 단위로 같아야 한다(설계 3.1).
 */
public final class AiContractCatalog {
    static final int MAX_TOOL_COUNT = 128;
    private static final int MAX_JSON_BYTES = 262_144;
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String systemId;
    private final String reviewPermission;
    private final Map<String, AiToolContract> contracts;
    private final List<String> permissionCodes;
    private final String digest;
    private final byte[] json;

    public AiContractCatalog(String systemId, String reviewPermission, List<AiToolRegistration> tools,
                             List<AiDocumentScopeRegistration> documents) {
        if (systemId == null || !systemId.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,63}")) {
            throw new IllegalStateException("AI 계약 시스템 ID 형식이 올바르지 않습니다.");
        }
        if (reviewPermission == null || !reviewPermission.matches("[A-Z0-9_]{1,64}")) {
            throw new IllegalStateException("AI 계약 검토 권한 형식이 올바르지 않습니다.");
        }
        // toolId는 ASCII이므로 String 자연 순서가 ASCII 바이트 순서와 같다.
        var sorted = new TreeMap<String, AiToolContract>();
        for (AiToolRegistration tool : tools) {
            if (sorted.putIfAbsent(tool.toolId(), tool.contract()) != null) throw new IllegalStateException("AI 도구 처리기 ID가 중복되었습니다.");
        }
        for (AiDocumentScopeRegistration document : documents) {
            if (sorted.putIfAbsent(document.toolId(), document.contract()) != null) throw new IllegalStateException("AI 문서 구획 ID가 중복되었습니다.");
        }
        if (sorted.size() > MAX_TOOL_COUNT) {
            throw new IllegalStateException("AI 계약 도구와 문서 구획 합계는 1~" + MAX_TOOL_COUNT + "개여야 합니다.");
        }
        var codes = new TreeSet<String>();
        codes.add(reviewPermission);
        sorted.values().forEach(contract -> codes.addAll(contract.requiredPermissions()));
        if (codes.size() > 256) throw new IllegalStateException("AI 계약 권한 코드는 256개 이하여야 합니다.");
        this.systemId = systemId;
        this.reviewPermission = reviewPermission;
        this.contracts = Collections.unmodifiableMap(sorted);
        this.permissionCodes = List.copyOf(codes);
        var body = new StringBuilder("nori-ai-contract/1\n").append("system:").append(systemId).append('\n')
                .append("review:").append(reviewPermission).append('\n');
        sorted.forEach((toolId, contract) -> body.append("tool:").append(contract.digest(toolId)).append('\n'));
        this.digest = AiAccessDecisionProvider.digestOf(body.toString().getBytes(StandardCharsets.UTF_8));
        this.json = serialize();
        if (json.length > MAX_JSON_BYTES) {
            throw new IllegalStateException("AI 계약 정규 JSON 응답은 " + MAX_JSON_BYTES + "바이트 이하여야 합니다.");
        }
    }

    boolean isEmpty() { return contracts.isEmpty(); }

    /** 등록되지 않은 도구·구획이면 null이다. */
    public AiToolContract contract(String toolId) { return contracts.get(toolId); }
    public String digest() { return digest; }
    /** 위임 비트맵 순서가 이 정렬 순서다. */
    public List<String> permissionCodes() { return permissionCodes; }
    public String reviewPermission() { return reviewPermission; }
    /** GET /internal/ai/v1/contract의 정규 JSON 응답 바이트다. */
    public byte[] json() { return json.clone(); }

    private byte[] serialize() {
        var tools = new ArrayList<Map<String, Object>>();
        contracts.forEach((toolId, contract) -> {
            var tool = new TreeMap<String, Object>();
            tool.put("inputSchema", contract.inputSchema());
            tool.put("outputSchema", contract.outputSchema());
            tool.put("requiredPermissions", List.copyOf(new TreeSet<>(contract.requiredPermissions())));
            tool.put("toolId", toolId);
            tools.add(tool);
        });
        var root = new TreeMap<String, Object>();
        root.put("contractDigest", digest);
        root.put("reviewPermission", reviewPermission);
        root.put("systemId", systemId);
        root.put("tools", tools);
        root.put("version", "1");
        return JSON.writeValueAsBytes(root);
    }
}
