package com.nori.ai.integration.web;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiAccessDecisionProvider.*;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.observability.AiRequestLog;
import com.nori.ai.integration.security.AiActorSigner;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** 판정 프로토콜 v2: 범위별 사전 판정 뒤 통과한 범위만 호스트 제공자에게 넘기고 범위별 판정을 돌려준다. */
public final class AiAccessDecisionController {
    public static final String PATH = "/internal/ai/v1/access-decisions";
    /** 판정 전용 본문 상한이다. 질의 /query는 64KiB를 유지한다. */
    public static final int MAX_REQUEST_BYTES = 512 * 1024;
    private static final Set<String> FIELDS = Set.of("version", "systemId", "subject", "jobId", "purpose", "boundaryId",
            "attempt", "expiresAt", "scopes", "inputDigest", "permissionDigest", "delegationId", "actorAssertion");
    private static final Set<String> SCOPE_FIELDS = Set.of("toolId", "resourceId", "rowId", "fieldId", "contractDigest");
    private final AiIntegrationProperties properties;
    private final AiDelegationCodec delegations;
    private final AiActorSigner actors;
    private final AiAccessDecisionProvider provider;
    private final AiContractCatalog catalog;
    private final byte[] tokenDigest;
    private final Clock clock;

    public AiAccessDecisionController(AiIntegrationProperties properties, AiDelegationCodec delegations,
                                      AiActorSigner actors, AiAccessDecisionProvider provider,
                                      AiContractCatalog catalog, Clock clock) {
        this.properties = properties;
        this.delegations = delegations;
        this.actors = actors;
        this.provider = provider;
        this.catalog = catalog;
        this.clock = clock;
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
        try {
            byte[] bytes = request.getInputStream().readNBytes(MAX_REQUEST_BYTES + 1);
            JsonNode body = AiInternalQueryController.parse(bytes, MAX_REQUEST_BYTES);
            String type = request.getContentType();
            if (type == null || !type.split(";", 2)[0].strip().equalsIgnoreCase("application/json")
                    || body == null || !body.isObject() || !Set.copyOf(body.propertyNames()).equals(FIELDS)
                    || !AiToolEnvelopeAssembler.validUnicode(body)) throw input();
            Decision decision = lookup(validate(request, body));
            // 브로커 요청이 정규 JSON이므로 파싱한 메아리 노드를 정렬 키로 다시 쓰면 응답도 정규형이다.
            var bound = new TreeMap<String, Object>();
            body.properties().forEach(entry -> {
                if (!Set.of("delegationId", "actorAssertion").contains(entry.getKey())) bound.put(entry.getKey(), entry.getValue());
            });
            bound.put("verdicts", decision.verdicts().stream().map(Enum::name).toList());
            bound.put("policyRevision", decision.policyRevision());
            bound.put("decisionId", decision.decisionId() == null ? null : decision.decisionId().toString());
            response.getOutputStream().write(AiInternalQueryController.JSON.writeValueAsBytes(bound));
        } catch (Failure failure) {
            error(response, failure.status(), failure.code());
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
            error(response, 400, "INPUT_INVALID");
        }
    }

    private Request validate(HttpServletRequest request, JsonNode body) {
        text(body, "version", "2");
        String system = text(body, "systemId", "[A-Za-z0-9_-]{1,64}");
        if (!properties.systemId().equals(system)) throw denied();
        String subject = text(body, "subject", "[A-Za-z0-9_-]{1,64}");
        String job = text(body, "jobId", "[A-Za-z0-9_-]{1,128}");
        String pdg = text(body, "permissionDigest", "[0-9a-f]{64}");
        Purpose purpose = Purpose.valueOf(text(body, "purpose", "[A-Z_]{1,32}"));
        UUID boundary = uuid(text(body, "boundaryId", "[0-9a-f-]{36}"));
        var attempt = body.get("attempt");
        if (!attempt.isIntegralNumber() || !attempt.canConvertToInt() || attempt.intValue() < 1) throw input();
        Instant expires = AiInternalQueryController.deadline(text(body, "expiresAt", "[0-9TZ:.\\-]{20,30}"));
        String digest = purpose.sends() ? text(body, "inputDigest", "[0-9a-f]{64}") : null;
        if (!purpose.sends() && !body.get("inputDigest").isNull()) throw input();
        AiInternalQueryController.equalHeader(request, "X-Request-Id", job);
        AiInternalQueryController.equalHeader(request, "X-Actor-Subject", subject);
        AiDelegationCodec.Verified verified;
        if (purpose.usesDelegation()) {
            if (!body.get("actorAssertion").isNull()) throw input();
            String delegation = text(body, "delegationId", "[A-Za-z0-9_-]{22,128}");
            AiInternalQueryController.equalHeader(request, "X-Delegation-Id", delegation);
            verified = delegations.verify(delegation, subject, pdg);
        } else {
            if (!body.get("delegationId").isNull() || request.getHeader("X-Delegation-Id") != null) throw input();
            verified = actors.verifyRead(text(body, "actorAssertion", "[A-Za-z0-9_.-]{16,32768}"), subject, pdg);
        }
        if (!clock.instant().isBefore(expires) || expires.isAfter(verified.expiresAt())) throw denied();
        var scopes = scopes(body.get("scopes"));
        // 첫 범위가 실제 소비 도구를 결속하며 나머지 근거도 같은 정본 승인에 포함합니다.
        if (purpose == Purpose.QUERY_SEND && (scopes.getFirst().rowId() != null
                || scopes.getFirst().toolId().startsWith("document."))) throw input();
        return new Request(system, subject, job, purpose, boundary, attempt.intValue(), expires,
                scopes, digest, pdg, verified.permissions());
    }

    /**
     * 범위별 사전 판정 뒤 통과한 범위만 제공자에게 넘긴다. 검증된 요청을 받으며 Request.scopes의 requiredPermissions는 무시하고
     * 카탈로그로 다시 계산한다. 사유는 (사유, toolId)마다 한 번 기록하고 subject·자원·행·필드는 기록하지 않는다.
     */
    public Decision lookup(Request request) {
        var reasons = new String[request.scopes().size()];
        Decision decision = evaluate(request, reasons);
        var log = new AiRequestLog(properties);
        var logged = new HashSet<List<String>>();
        for (int index = 0; index < reasons.length; index++) {
            String tool = request.scopes().get(index).toolId();
            if (reasons[index] != null && logged.add(List.of(reasons[index], tool))) {
                log.internal("access", 200, reasons[index], request.jobId(), tool);
            }
        }
        return decision;
    }

    private Decision evaluate(Request request, String[] reasons) {
        if (provider == null) return unknown(reasons, "NO_PROVIDER");
        if (request.purpose() == Purpose.QUERY_SEND && properties.control().queryProtocolVersion() != 1) return unknown(reasons, "QUERY_PROTOCOL");
        var verdicts = new Verdict[reasons.length];
        var passed = new ArrayList<Scope>();
        var positions = new ArrayList<Integer>();
        for (int index = 0; index < reasons.length; index++) {
            Scope scope = request.scopes().get(index);
            AiToolContract contract = catalog.contract(scope.toolId());
            if (contract == null || !contract.digest(scope.toolId()).equals(scope.contractDigest())) {
                verdicts[index] = Verdict.UNKNOWN;
                reasons[index] = "CONTRACT_STALE";
                continue;
            }
            var required = new HashSet<>(contract.requiredPermissions());
            if (request.purpose() == Purpose.REVIEW_READ) required.add(catalog.reviewPermission());
            // 위임 권한 지문이 비트맵과 결속되므로 정상 브로커에서는 일어나지 않는 방어 검사다.
            if (!request.permissions().containsAll(required)) {
                verdicts[index] = Verdict.DENY;
                reasons[index] = "PERMISSION_CEILING";
                continue;
            }
            passed.add(new Scope(scope.toolId(), scope.resourceId(), scope.rowId(), scope.fieldId(), scope.contractDigest(), required));
            positions.add(index);
        }
        if (passed.isEmpty() || request.purpose().sends() && passed.size() != reasons.length) {
            for (int index = 0; index < verdicts.length; index++) if (verdicts[index] == null) verdicts[index] = Verdict.UNKNOWN;
            return new Decision(List.of(verdicts), 0, null);
        }
        final Decision provided;
        try {
            provided = provider.decide(new Request(request.systemId(), request.subject(), request.jobId(), request.purpose(),
                    request.boundaryId(), request.attempt(), request.expiresAt(), passed, request.inputDigest(),
                    request.permissionDigest(), request.permissions()));
        } catch (RuntimeException unavailable) {
            return unknown(reasons, "PROVIDER_FAILED");
        }
        if (provided == null || provided.verdicts() == null || provided.verdicts().size() != passed.size()
                || provided.verdicts().stream().anyMatch(Objects::isNull) || provided.policyRevision() <= 0
                || provided.decisionId() == null) return unknown(reasons, "PROVIDER_INVALID");
        for (int index = 0; index < positions.size(); index++) {
            int position = positions.get(index);
            verdicts[position] = provided.verdicts().get(index);
            if (verdicts[position] == Verdict.UNKNOWN) reasons[position] = "PROVIDER_UNKNOWN";
        }
        if (!clock.instant().isBefore(request.expiresAt())) return unknown(reasons, "DEADLINE");
        return new Decision(List.of(verdicts), provided.policyRevision(), provided.decisionId());
    }

    private static Decision unknown(String[] reasons, String reason) {
        Arrays.fill(reasons, reason);
        return new Decision(Collections.nCopies(reasons.length, Verdict.UNKNOWN), 0, null);
    }

    void consumeQuery(String approval, String system, String job, String subject, String pdg, String tool, byte[] input,
                      Map<String, Object> arguments, List<com.nori.ai.integration.api.AiToolCall.Target> targets, Instant expiresAt) {
        if (provider == null) return;
        if (approval == null) throw denied();
        AiToolContract contract = catalog.contract(tool);
        if (contract == null) throw denied();
        try {
            if (!provider.consumeQuery(new QueryUse(uuid(approval), system, job, subject, pdg, tool,
                    AiAccessDecisionProvider.digestOf(input), contract.digest(tool), arguments, targets, expiresAt))) throw denied();
        } catch (IllegalArgumentException invalid) {
            throw denied();
        }
    }

    private static List<Scope> scopes(JsonNode list) {
        if (!list.isArray() || list.isEmpty() || list.size() > 256) throw input();
        var scopes = new ArrayList<Scope>();
        var unique = new HashSet<Scope>();
        for (JsonNode scope : list) {
            if (!scope.isObject() || !Set.copyOf(scope.propertyNames()).equals(SCOPE_FIELDS)) throw input();
            String row = scope.get("rowId").isNull() ? null : text(scope, "rowId", "[^\\p{Cc}]{1,256}");
            String field = scope.get("fieldId").isNull() ? null : text(scope, "fieldId", "[A-Za-z0-9_.-]{1,128}");
            if (row == null && field != null) throw input();
            var value = new Scope(text(scope, "toolId", "[A-Za-z0-9_.-]{1,128}"),
                    text(scope, "resourceId", "[^\\p{Cc}]{1,256}"), row, field, text(scope, "contractDigest", "[0-9a-f]{64}"), Set.of());
            if (!unique.add(value)) throw input();
            scopes.add(value);
        }
        return scopes;
    }

    private static UUID uuid(String value) {
        UUID uuid = UUID.fromString(value);
        if (!uuid.toString().equals(value)) throw new IllegalArgumentException();
        return uuid;
    }
    private static String text(JsonNode node, String field, String pattern) {
        var value = node.get(field);
        if (value == null || !value.isString() || !value.asString().matches(pattern)) throw input();
        return value.asString();
    }
    private static void error(HttpServletResponse response, int status, String code) throws IOException {
        response.setStatus(status);
        response.getOutputStream().write(AiInternalQueryController.JSON.writeValueAsBytes(Map.of("error", code)));
    }
    private static Failure input() { return new Failure(400, "INPUT_INVALID", "delegate"); }
    private static Failure denied() { return new Failure(403, "DELEGATION_DENIED", "delegate"); }
}
