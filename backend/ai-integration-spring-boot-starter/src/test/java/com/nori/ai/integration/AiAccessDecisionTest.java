package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;
import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.security.AiActorSigner;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.web.AiAccessDecisionController;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class AiAccessDecisionTest {
    private static final String JOB = "fixture-job";
    private static final String SUBJECT = "reader_1";
    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path directory;

    @Test void readUsesCurrentAssertionWhileSendRequiresExactDelegationScopeAndInput() throws Exception {
        var h = new Harness(directory);
        var codes = Set.of("EQP_READ", "MODEL_READ");
        var consumer = h.scope("example.read", Harness.EXAMPLE, "EQP", null, null);
        var producer = h.scope("example.read", Harness.EXAMPLE, "EQP", "row:1", "value");
        var body = h.body("QUERY_SEND", codes, List.of(consumer));
        assertThat(h.json(h.send(body)).get("verdicts").toString()).isEqualTo("[\"ALLOW\"]");
        body.put("scopes", List.of(consumer, producer));
        var approved = h.json(h.send(body));
        assertThat(approved.get("verdicts").toString()).isEqualTo("[\"ALLOW\",\"ALLOW\"]");
        assertThat(approved.get("scopes").get(1).get("rowId").asString()).isEqualTo("row:1");
        body.put("scopes", List.of(producer, consumer));
        assertThat(h.send(body).getStatus()).isEqualTo(400);
        body.put("scopes", List.of(consumer, h.scope("unknown.read", Harness.EXAMPLE, "EQP", "row:1", "value")));
        assertThat(h.json(h.send(body)).get("verdicts").toString()).isEqualTo("[\"UNKNOWN\",\"UNKNOWN\"]");
        body.put("scopes", List.of(consumer, producer, producer));
        assertThat(h.send(body).getStatus()).isEqualTo(400);
        body.put("scopes", List.of(consumer));
        assertThat(call(h.endpoint, body, "invalid", (String) body.get("delegationId")).getStatus()).isEqualTo(401);
        body.put("attempt", true);
        assertThat(h.send(body).getStatus()).isEqualTo(400);
        body.put("attempt", 1);
        String assertion = h.actor.sign(new AiRequestIdentity(true, SUBJECT, codes), null);
        body.put("purpose", "RESULT_READ");
        body.put("inputDigest", null);
        body.put("actorAssertion", assertion);
        assertThat(h.send(body).getStatus()).isEqualTo(400);
        body.put("delegationId", null);
        assertThat(h.json(h.send(body)).get("verdicts").toString()).isEqualTo("[\"ALLOW\"]");
        body.put("actorAssertion", h.actor.signJob(new AiRequestIdentity(true, SUBJECT, codes)));
        assertThat(h.send(body).getStatus()).isEqualTo(403);
        body.put("actorAssertion", assertion);
        body.put("expiresAt", NOW.plusSeconds(61).toString());
        assertThat(h.send(body).getStatus()).isEqualTo(403);
    }

    @Test void v2RejectsVersionOneAndRegistrationRevision() throws Exception {
        var h = new Harness(directory);
        h.answer(List.of("ALLOW"));
        var body = h.body("RESULT_READ", Harness.TABLE, List.of(h.scope("example.read", Harness.EXAMPLE, "EQP", "row:1", "value")));
        assertThat(h.send(body).getStatus()).isEqualTo(200);
        var v1 = new LinkedHashMap<>(body);
        v1.put("version", "1");
        v1.put("registrationRevision", "phase3");
        assertThat(h.send(v1).getStatus()).isEqualTo(400);
        var withRevision = new LinkedHashMap<>(body);
        withRevision.put("registrationRevision", "phase3");
        assertThat(h.send(withRevision).getStatus()).isEqualTo(400);
    }

    @Test void contractStaleIsUnknownForThatScopeOnlyAndLogged() throws Exception {
        var h = new Harness(directory);
        h.answer(List.of("ALLOW"));
        var stale = h.scope("example.read", Harness.EXAMPLE, "EQP", "row:2", "value");
        stale.put("contractDigest", "0".repeat(64));
        var body = h.body("RESULT_READ", Harness.TABLE, List.of(stale,
                h.scope("missing.read", Harness.EXAMPLE, "EQP", "row:3", "value"),
                h.scope("example.read", Harness.EXAMPLE, "EQP", "row:1", "value")));
        var logs = Harness.logs(() -> {
            var response = h.json(h.send(body));
            assertThat(response.get("verdicts").toString()).isEqualTo("[\"UNKNOWN\",\"UNKNOWN\",\"ALLOW\"]");
            assertThat(response.get("policyRevision").asLong()).isEqualTo(7);
        });
        assertThat(h.calls()).isEqualTo(1);
        assertThat(h.scopeCount(0)).isEqualTo(1);
        assertThat(logs).contains("stage=access httpStatus=200 code=CONTRACT_STALE");
    }

    @Test void prechecksWithoutProviderReturnZeroRevisionWithoutAllow() throws Exception {
        var h = new Harness(directory);
        h.answer(List.of("ALLOW"));
        var stale = h.scope("example.read", Harness.EXAMPLE, "EQP", "row:1", "value");
        stale.put("contractDigest", "0".repeat(64));
        var reader = Set.of("EQP_READ");
        var response = h.json(h.send(h.body("RESULT_READ", reader,
                List.of(stale, h.scope("example.read", Harness.EXAMPLE, "EQP", "row:2", "value")))));
        assertThat(response.get("verdicts").toString()).isEqualTo("[\"UNKNOWN\",\"DENY\"]");
        assertThat(response.get("policyRevision").asLong()).isZero();
        assertThat(response.get("decisionId").isNull()).isTrue();
        assertThat(h.calls()).isZero();
    }

    @Test void ceilingViolationIsDeny() throws Exception {
        var h = new Harness(directory);
        h.answer(List.of("ALLOW"));
        var logs = Harness.logs(() -> assertThat(h.lookup(Set.of("EQP_READ"))).containsExactly("DENY", "ALLOW"));
        assertThat(logs).contains("code=PERMISSION_CEILING");
        assertThat(h.calls()).isEqualTo(1);
        assertThat(h.scopeCount(0)).isEqualTo(1);
    }

    @Test void reviewReadRequiresCatalogReviewPermission() throws Exception {
        var h = new Harness(directory);
        h.answer(List.of("ALLOW", "ALLOW"));
        var scopes = List.of(h.scope("example.read", Harness.EXAMPLE, "EQP", "row:1", "value"),
                h.scope("document.user", Harness.DOCUMENT, "user", null, null));
        var reader = Set.of("DOC_READ", "EQP_READ", "MODEL_READ");
        var denied = h.json(h.send(h.body("REVIEW_READ", reader, scopes)));
        assertThat(denied.get("verdicts").toString()).isEqualTo("[\"DENY\",\"DENY\"]");
        assertThat(h.calls()).isZero();
        var allowed = h.json(h.send(h.body("REVIEW_READ", Harness.TABLE, scopes)));
        assertThat(allowed.get("verdicts").toString()).isEqualTo("[\"ALLOW\",\"ALLOW\"]");
        assertThat(h.calls()).isEqualTo(1);
        assertThat(h.required(0, 0)).containsExactlyInAnyOrder("AI_REVIEW", "EQP_READ", "MODEL_READ");
        assertThat(h.required(0, 1)).containsExactlyInAnyOrder("AI_REVIEW", "DOC_READ");
    }

    @Test void sendCallsProviderOnlyWhenAllPrechecksAllow() throws Exception {
        var h = new Harness(directory);
        h.answer(List.of("ALLOW", "ALLOW"));
        var stale = h.scope("other.read", Harness.OTHER, "EQP", "row:1", "value");
        stale.put("contractDigest", "0".repeat(64));
        var consumer = h.scope("example.read", Harness.EXAMPLE, "EQP", null, null);
        var blocked = h.json(h.send(h.body("QUERY_SEND", Harness.TABLE, List.of(consumer, stale))));
        assertThat(blocked.get("verdicts").toString()).isEqualTo("[\"UNKNOWN\",\"UNKNOWN\"]");
        assertThat(blocked.get("policyRevision").asLong()).isZero();
        assertThat(blocked.get("decisionId").isNull()).isTrue();
        assertThat(h.calls()).isZero();
        var sent = h.json(h.send(h.body("QUERY_SEND", Harness.TABLE,
                List.of(consumer, h.scope("other.read", Harness.OTHER, "EQP", "row:1", "value")))));
        assertThat(sent.get("verdicts").toString()).isEqualTo("[\"ALLOW\",\"ALLOW\"]");
        assertThat(h.calls()).isEqualTo(1);
    }

    @Test void providerFailureIsUnknownForAllScopes() throws Exception {
        var h = new Harness(directory);
        h.fail();
        var body = h.body("RESULT_READ", Harness.TABLE, List.of(h.scope("example.read", Harness.EXAMPLE, "EQP", "row:1", "value"),
                h.scope("document.user", Harness.DOCUMENT, "user", null, null)));
        var logs = Harness.logs(() -> {
            var response = h.json(h.send(body));
            assertThat(response.get("verdicts").toString()).isEqualTo("[\"UNKNOWN\",\"UNKNOWN\"]");
            assertThat(response.get("policyRevision").asLong()).isZero();
            assertThat(response.get("decisionId").isNull()).isTrue();
        });
        assertThat(h.calls()).isEqualTo(1);
        assertThat(logs).contains("code=PROVIDER_FAILED");
    }

    private static MockHttpServletResponse call(AiAccessDecisionController endpoint, Map<String, Object> body,
                                                String token, String delegation) throws Exception {
        var request = new MockHttpServletRequest("POST", AiAccessDecisionController.PATH);
        request.setContentType("application/json");
        request.addHeader("Authorization", "Bearer " + token);
        request.addHeader("X-Request-Id", JOB);
        request.addHeader("X-Actor-Subject", body.get("subject"));
        if (delegation != null) request.addHeader("X-Delegation-Id", delegation);
        request.setContent(JSON.writeValueAsBytes(body));
        var response = new MockHttpServletResponse();
        endpoint.handle(request, response);
        return response;
    }

    /** 판정 경계 시험의 배선. 카탈로그 정본은 EXAMPLE·OTHER 도구와 document.user 구획, 검토 권한 AI_REVIEW다. */
    static final class Harness {
        static final AiToolContract EXAMPLE = new AiToolContract("resource:string", "value:string", Set.of("EQP_READ", "MODEL_READ"));
        static final AiToolContract OTHER = new AiToolContract("resource:string", "value:string", Set.of("EQP_READ"));
        static final AiToolContract DOCUMENT = new AiToolContract("document.user.v1", "permission.v1", Set.of("DOC_READ"));
        static final Set<String> TABLE = Set.of("AI_REVIEW", "DOC_READ", "EQP_READ", "MODEL_READ");
        final AiDelegationCodec codec;
        final AiActorSigner actor;
        final AiAccessDecisionController endpoint;
        final String token;
        final List<AiAccessDecisionProvider.Request> requests = new CopyOnWriteArrayList<>();
        private volatile List<AiAccessDecisionProvider.Verdict> answer;
        private volatile boolean failing;

        Harness(Path directory) throws Exception {
            var source = PhaseTwoFixtures.keys(directory.resolve(UUID.randomUUID().toString()), "http://127.0.0.1:8111",
                    AiIntegrationProperties.BrowserCredential.HEADER, TABLE.stream().sorted().toList()).properties();
            Path credential = source.delegationKeyFile().resolveSibling("broker-internal");
            token = UUID.randomUUID().toString();
            Files.writeString(credential, token);
            var properties = new AiIntegrationProperties(true, source.browserCredential(), source.systemId(), source.issuer(),
                    source.gatewayBaseUrl(), source.serviceTokenFile(), source.actorPrivateJwkFile(), credential, source.delegationKeyFile(), "AI_REVIEW");
            var catalog = new AiContractCatalog(properties.systemId(), "AI_REVIEW",
                    List.of(AiToolRegistration.of("example.read", EXAMPLE, call -> AiToolResultBoundaryTest.success()),
                            AiToolRegistration.of("other.read", OTHER, call -> AiToolResultBoundaryTest.success())),
                    List.of(new AiDocumentScopeRegistration("document.user", DOCUMENT)));
            var clock = Clock.fixed(NOW, ZoneOffset.UTC);
            codec = new AiDelegationCodec(properties, catalog, clock);
            actor = new AiActorSigner(properties, catalog, codec, clock);
            var provider = new AiAccessDecisionProvider() {
                @Override public Decision decide(Request request) {
                    requests.add(request);
                    if (failing) throw new IllegalStateException("제공자 장애 대역");
                    var verdicts = answer == null ? Collections.nCopies(request.scopes().size(), Verdict.ALLOW) : answer;
                    return new Decision(verdicts, 7, UUID.fromString("00000000-0000-4000-8000-000000000003"));
                }
                @Override public boolean consumeQuery(QueryUse use) { return false; }
            };
            endpoint = new AiAccessDecisionController(properties, codec, actor, provider, catalog, clock);
        }

        void answer(List<String> verdicts) { answer = verdicts.stream().map(AiAccessDecisionProvider.Verdict::valueOf).toList(); }
        void fail() { failing = true; }
        int calls() { return requests.size(); }
        int scopeCount(int call) { return requests.get(call).scopes().size(); }
        Set<String> required(int call, int scope) { return requests.get(call).scopes().get(scope).requiredPermissions(); }

        /** 위임 검증을 거치지 않은 요청으로 사전 판정의 권한 상한 방어를 직접 확인한다. */
        List<String> lookup(Set<String> permissions) {
            var request = new AiAccessDecisionProvider.Request("Example_1", SUBJECT, JOB, AiAccessDecisionProvider.Purpose.RESULT_READ,
                    UUID.randomUUID(), 1, NOW.plusSeconds(20), List.of(
                    new AiAccessDecisionProvider.Scope("example.read", "EQP", "row:1", "value", EXAMPLE.digest("example.read"), Set.of()),
                    new AiAccessDecisionProvider.Scope("other.read", "EQP", "row:1", "value", OTHER.digest("other.read"), Set.of())),
                    null, AiDelegationCodec.digest(permissions), permissions);
            return endpoint.lookup(request).verdicts().stream().map(Enum::name).toList();
        }

        Map<String, Object> scope(String tool, AiToolContract contract, String resource, String row, String field) {
            var scope = new LinkedHashMap<String, Object>();
            scope.put("toolId", tool);
            scope.put("resourceId", resource);
            scope.put("rowId", row);
            scope.put("fieldId", field);
            scope.put("contractDigest", contract.digest(tool));
            return scope;
        }

        Map<String, Object> body(String purpose, Set<String> permissions, List<Map<String, Object>> scopes) {
            var kind = AiAccessDecisionProvider.Purpose.valueOf(purpose);
            var body = new LinkedHashMap<String, Object>();
            body.put("version", "2");
            body.put("systemId", "Example_1");
            body.put("subject", SUBJECT);
            body.put("jobId", JOB);
            body.put("purpose", purpose);
            body.put("boundaryId", UUID.randomUUID().toString());
            body.put("attempt", 1);
            body.put("expiresAt", NOW.plusSeconds(20).toString());
            body.put("scopes", scopes);
            body.put("inputDigest", kind.sends() ? "b".repeat(64) : null);
            body.put("permissionDigest", AiDelegationCodec.digest(permissions));
            body.put("delegationId", kind.usesDelegation() ? codec.issue(SUBJECT, permissions) : null);
            body.put("actorAssertion", kind.usesDelegation() ? null : actor.sign(new AiRequestIdentity(true, SUBJECT, permissions), null));
            return body;
        }

        MockHttpServletResponse send(Map<String, Object> body) throws Exception {
            return call(endpoint, body, token, (String) body.get("delegationId"));
        }

        tools.jackson.databind.JsonNode json(MockHttpServletResponse response) throws Exception {
            assertThat(response.getStatus()).isEqualTo(200);
            return JSON.readTree(response.getContentAsByteArray());
        }

        interface Check { void run() throws Exception; }

        /** 판정 로그를 모아 돌려준다. 로그 안전성 시험도 같은 수집을 쓴다. */
        static String logs(Check check) throws Exception {
            var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(com.nori.ai.integration.observability.AiRequestLog.class);
            var original = logger.getLevel();
            var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
            events.start();
            logger.addAppender(events);
            logger.setLevel(ch.qos.logback.classic.Level.INFO);
            try {
                check.run();
                return String.join("\n", events.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList());
            } finally {
                logger.detachAppender(events);
                events.stop();
                logger.setLevel(original);
            }
        }
    }
}
