package com.nori.ai.integration.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public interface AiAccessDecisionProvider {
    enum Purpose {
        QUERY_SEND, QUERY_RESULT, MODEL_SEND, RESULT_COMMIT, HISTORY_USE, RESULT_READ, HISTORY_READ,
        EVIDENCE_READ, EXPORT_READ, AUDIT_READ, REVIEW_READ;

        public boolean sends() { return this == QUERY_SEND || this == MODEL_SEND; }
        public boolean usesDelegation() { return sends() || this == QUERY_RESULT || this == RESULT_COMMIT || this == HISTORY_USE; }
    }

    enum Verdict { ALLOW, DENY, UNKNOWN }

    record Contract(String inputSchema, String outputSchema, Set<String> requiredPermissions) {
        public Contract { requiredPermissions = Set.copyOf(requiredPermissions); }

        public String digest(String toolId) {
            return digestOf(String.join("\n", toolId, inputSchema, outputSchema,
                    String.join(",", requiredPermissions.stream().sorted().toList())).getBytes(StandardCharsets.UTF_8));
        }
    }

    record Scope(String toolId, String resourceId, String rowId, String fieldId, String contractDigest) {}

    record Request(String systemId, String subject, String jobId, Purpose purpose, UUID boundaryId,
                   int attempt, String registrationRevision, Instant expiresAt, List<Scope> scopes,
                   String inputDigest, String permissionDigest, Set<String> permissions) {
        public Request {
            scopes = List.copyOf(scopes);
            permissions = Set.copyOf(permissions);
        }
    }

    record Decision(Verdict verdict, long policyRevision, UUID decisionId) {
        public static Decision unknown() { return new Decision(Verdict.UNKNOWN, 0, null); }
    }

    record QueryUse(UUID decisionId, String systemId, String jobId, String subject, String permissionDigest,
                    String toolId, String inputDigest, String registrationRevision, Map<String, Object> arguments, List<AiToolCall.Target> targets,
                    Instant expiresAt) {}

    Contract contract(String toolId);
    Decision decide(Request request);
    boolean consumeQuery(QueryUse use);

    static String digestOf(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure); }
    }
}
