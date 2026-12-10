package com.nori.ai.integration.api;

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

    /** requiredPermissions는 스타터가 카탈로그 계약(검토 열람이면 검토 권한 포함)으로 채운다. */
    record Scope(String toolId, String resourceId, String rowId, String fieldId, String contractDigest,
                 Set<String> requiredPermissions) {
        public Scope { requiredPermissions = Set.copyOf(requiredPermissions); }
    }

    record Request(String systemId, String subject, String jobId, Purpose purpose, UUID boundaryId,
                   int attempt, Instant expiresAt, List<Scope> scopes,
                   String inputDigest, String permissionDigest, Set<String> permissions) {
        public Request {
            scopes = List.copyOf(scopes);
            permissions = Set.copyOf(permissions);
        }
    }

    /** verdicts[i]는 Request.scopes[i]의 판정이다. */
    record Decision(List<Verdict> verdicts, long policyRevision, UUID decisionId) {}

    record QueryUse(UUID decisionId, String systemId, String jobId, String subject, String permissionDigest,
                    String toolId, String inputDigest, String contractDigest, Map<String, Object> arguments,
                    List<AiToolCall.Target> targets, Instant expiresAt) {}

    /** verdicts.size() == request.scopes().size(), policyRevision > 0, decisionId != null을 반환한다. */
    Decision decide(Request request);
    boolean consumeQuery(QueryUse use);

    static String digestOf(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException failure) { throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", failure); }
    }
}
