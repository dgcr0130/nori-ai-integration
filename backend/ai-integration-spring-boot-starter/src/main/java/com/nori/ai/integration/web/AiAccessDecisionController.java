package com.nori.ai.integration.web;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiAccessDecisionProvider.*;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiIntegrationProperties;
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
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import tools.jackson.databind.JsonNode;

public final class AiAccessDecisionController {
    public static final String PATH = "/internal/ai/v1/access-decisions";
    private static final Set<String> FIELDS = Set.of("version", "systemId", "subject", "jobId", "purpose", "boundaryId",
            "attempt", "registrationRevision", "expiresAt", "scopes", "inputDigest", "permissionDigest", "delegationId", "actorAssertion");
    private static final Set<String> SCOPE_FIELDS = Set.of("toolId", "resourceId", "rowId", "fieldId", "contractDigest");
    private final AiIntegrationProperties properties;
    private final AiDelegationCodec delegations;
    private final AiActorSigner actors;
    private final AiAccessDecisionProvider provider;
    private final byte[] tokenDigest;
    private final Set<String> handlers;
    private final String registrationRevision;
    private final Clock clock;

    public AiAccessDecisionController(AiIntegrationProperties properties, AiDelegationCodec delegations,
                                      AiActorSigner actors, AiAccessDecisionProvider provider,
                                      List<AiToolRegistration> registrations, Clock clock, String registrationRevision) {
        this.properties = properties;
        this.delegations = delegations;
        this.actors = actors;
        this.provider = provider;
        this.handlers = registrations.stream().map(AiToolRegistration::toolId).collect(Collectors.toUnmodifiableSet());
        this.clock = clock;
        this.registrationRevision = registrationRevision;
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
            byte[] bytes = request.getInputStream().readNBytes(AiInternalQueryController.MAX_REQUEST_BYTES + 1);
            JsonNode body = AiInternalQueryController.parse(bytes);
            String type = request.getContentType();
            if (type == null || !type.split(";", 2)[0].strip().equalsIgnoreCase("application/json")
                    || body == null || !body.isObject() || !Set.copyOf(body.propertyNames()).equals(FIELDS)
                    || !AiToolEnvelopeAssembler.validUnicode(body)) throw input();
            Decision decision = lookup(validate(request, body));
            var bound = new LinkedHashMap<String, Object>();
            body.properties().forEach(entry -> {
                if (!Set.of("delegationId", "actorAssertion").contains(entry.getKey())) bound.put(entry.getKey(), entry.getValue());
            });
            bound.put("verdict", decision.verdict().name());
            bound.put("policyRevision", decision.policyRevision());
            bound.put("decisionId", decision.decisionId());
            response.getOutputStream().write(AiInternalQueryController.JSON.writeValueAsBytes(bound));
        } catch (Failure failure) {
            error(response, failure.status(), failure.code());
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
            error(response, 400, "INPUT_INVALID");
        }
    }

    private Request validate(HttpServletRequest request, JsonNode body) {
        text(body, "version", "1");
        String system = text(body, "systemId", "[A-Za-z0-9_-]{1,64}");
        if (!properties.systemId().equals(system)) throw denied();
        String subject = text(body, "subject", "[A-Za-z0-9_-]{1,64}");
        String job = text(body, "jobId", "[A-Za-z0-9_-]{1,128}");
        String revision = text(body, "registrationRevision", "[A-Za-z0-9_.-]{1,128}");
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
        return new Request(system, subject, job, purpose, boundary, attempt.intValue(), revision, expires,
                scopes, digest, pdg, verified.permissions());
    }

    private Decision lookup(Request request) {
        if (provider == null || !request.registrationRevision().equals(registrationRevision)) return Decision.unknown();
        if (request.purpose() == Purpose.QUERY_SEND && properties.control().queryProtocolVersion() != 1) return Decision.unknown();
        try {
            for (Scope scope : request.scopes()) {
                Contract contract = provider.contract(scope.toolId());
                if (contract == null || !contract.digest(scope.toolId()).equals(scope.contractDigest())) return Decision.unknown();
                if (!scope.toolId().startsWith("document.")) {
                    var configured = properties.tools().stream().filter(tool -> tool.id().equals(scope.toolId())).findFirst();
                    if (!handlers.contains(scope.toolId()) || configured.isEmpty()
                            || !Set.copyOf(configured.get().requiredPermissions()).equals(contract.requiredPermissions())) return Decision.unknown();
                }
                if (!request.permissions().containsAll(contract.requiredPermissions())) return Decision.unknown();
            }
            Decision decision = provider.decide(request);
            return decision != null && decision.verdict() != null && decision.policyRevision() > 0
                    && decision.decisionId() != null && clock.instant().isBefore(request.expiresAt())
                    ? decision : Decision.unknown();
        } catch (RuntimeException unavailable) {
            return Decision.unknown();
        }
    }

    void consumeQuery(String approval, String system, String job, String subject, String pdg, String tool, byte[] input,
                      Map<String, Object> arguments, List<com.nori.ai.integration.api.AiToolCall.Target> targets, Instant expiresAt) {
        if (provider == null) return;
        if (approval == null || registrationRevision == null || registrationRevision.isBlank()) throw denied();
        try {
            if (provider.contract(tool) == null || !provider.consumeQuery(
                    new QueryUse(uuid(approval), system, job, subject, pdg, tool, AiAccessDecisionProvider.digestOf(input), registrationRevision, arguments, targets, expiresAt))) throw denied();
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
                    text(scope, "resourceId", "[^\\p{Cc}]{1,256}"), row, field, text(scope, "contractDigest", "[0-9a-f]{64}"));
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
