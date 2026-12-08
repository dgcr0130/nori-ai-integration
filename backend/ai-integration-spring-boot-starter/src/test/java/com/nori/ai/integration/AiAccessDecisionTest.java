package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;
import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.security.AiActorSigner;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.web.AiAccessDecisionController;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

class AiAccessDecisionTest {
    private static final Set<String> CODES = Set.of("EQP_READ", "MODEL_READ");
    private static final ContractProvider POLICY = new ContractProvider();
    private static final String JOB = "fixture-job";
    private static final String SUBJECT = "reader_1";
    private static final Instant NOW = Instant.parse("2026-12-08T00:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path directory;

    @Test void readUsesCurrentAssertionWhileSendRequiresExactDelegationScopeAndInput() throws Exception {
        var source = PhaseTwoFixtures.keys(directory, "http://127.0.0.1:8111",
                AiIntegrationProperties.BrowserCredential.HEADER, List.copyOf(CODES)).properties();
        Path credential = directory.resolve("broker-internal");
        String token = UUID.randomUUID().toString();
        Files.writeString(credential, token);
        var properties = new AiIntegrationProperties(true, source.browserCredential(), source.systemId(), source.issuer(),
                source.gatewayBaseUrl(), source.serviceTokenFile(), source.actorPrivateJwkFile(), credential, source.delegationKeyFile(),
                source.permissionCodes(), "EQP_READ", List.of(new AiIntegrationProperties.Tool("example.read", List.copyOf(CODES))));
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var codec = new AiDelegationCodec(properties, clock);
        var actor = new AiActorSigner(properties, codec, clock);
        var endpoint = new AiAccessDecisionController(properties, codec, actor, POLICY,
                List.of(AiToolRegistration.of("example.read", call -> AiToolResultBoundaryTest.success())), clock, "phase3");
        String delegation = codec.issue(SUBJECT, CODES);
        String assertion = actor.sign(new AiRequestIdentity(true, SUBJECT, CODES), null);
        var body = new LinkedHashMap<String, Object>();
        body.put("version", "1");
        body.put("systemId", properties.systemId());
        body.put("subject", SUBJECT);
        body.put("jobId", JOB);
        body.put("purpose", "QUERY_SEND");
        body.put("boundaryId", UUID.randomUUID().toString());
        body.put("attempt", 1);
        body.put("registrationRevision", "phase3");
        body.put("expiresAt", NOW.plusSeconds(20).toString());
        body.put("permissionDigest", AiDelegationCodec.digest(CODES));
        String contract = POLICY.contract("example.read").digest("example.read");
        var consumer = new AiAccessDecisionProvider.Scope("example.read", "EQP", null, null, contract);
        var producer = new AiAccessDecisionProvider.Scope("example.read", "EQP", "row:1", "value", contract);
        body.put("scopes", List.of(consumer));
        body.put("inputDigest", "b".repeat(64));
        body.put("delegationId", delegation);
        body.put("actorAssertion", null);
        assertThat(call(endpoint, body, token, delegation).getStatus()).isEqualTo(200);
        assertThat(JSON.readTree(call(endpoint, body, token, delegation).getContentAsByteArray()).get("verdict").asString()).isEqualTo("ALLOW");
        body.put("scopes", List.of(consumer, producer));
        var approved = JSON.readTree(call(endpoint, body, token, delegation).getContentAsByteArray());
        assertThat(approved.get("verdict").asString()).isEqualTo("ALLOW");
        assertThat(approved.get("scopes").get(1).get("rowId").asString()).isEqualTo("row:1");
        body.put("scopes", List.of(producer, consumer));
        assertThat(call(endpoint, body, token, delegation).getStatus()).isEqualTo(400);
        body.put("scopes", List.of(consumer, new AiAccessDecisionProvider.Scope("unknown.read", "EQP", "row:1", "value", contract)));
        assertThat(JSON.readTree(call(endpoint, body, token, delegation).getContentAsByteArray()).get("verdict").asString())
                .isEqualTo("UNKNOWN");
        body.put("scopes", List.of(consumer, producer, producer));
        assertThat(call(endpoint, body, token, delegation).getStatus()).isEqualTo(400);
        body.put("scopes", List.of(consumer));
        assertThat(call(endpoint, body, "invalid", delegation).getStatus()).isEqualTo(401);
        body.put("attempt", true);
        assertThat(call(endpoint, body, token, delegation).getStatus()).isEqualTo(400);
        body.put("attempt", 1);
        body.put("purpose", "RESULT_READ");
        body.put("inputDigest", null);
        body.put("actorAssertion", assertion);
        assertThat(call(endpoint, body, token, delegation).getStatus()).isEqualTo(400);
        body.put("delegationId", null);
        assertThat(JSON.readTree(call(endpoint, body, token, null).getContentAsByteArray()).get("verdict").asString()).isEqualTo("ALLOW");
        body.put("actorAssertion", actor.signJob(new AiRequestIdentity(true, SUBJECT, CODES)));
        assertThat(call(endpoint, body, token, null).getStatus()).isEqualTo(403);
        body.put("actorAssertion", assertion);
        body.put("expiresAt", NOW.plusSeconds(61).toString());
        assertThat(call(endpoint, body, token, null).getStatus()).isEqualTo(403);
    }

    private static MockHttpServletResponse call(AiAccessDecisionController endpoint, Map<String, Object> body,
                                                String token, String delegation) throws Exception {
        var request = new MockHttpServletRequest("POST", AiAccessDecisionController.PATH);
        request.setContentType("application/json");
        request.addHeader("Authorization", "Bearer " + token);
        request.addHeader("X-Request-Id", JOB);
        request.addHeader("X-Actor-Subject", SUBJECT);
        if (delegation != null) request.addHeader("X-Delegation-Id", delegation);
        request.setContent(JSON.writeValueAsBytes(body));
        var response = new MockHttpServletResponse();
        endpoint.handle(request, response);
        return response;
    }

    static final class ContractProvider implements AiAccessDecisionProvider {
        @Override public Contract contract(String toolId) {
            return toolId.equals("example.read") ? new Contract("resource:string", "value:string", CODES) : null;
        }
        @Override public Decision decide(Request request) { return new Decision(Verdict.ALLOW, 1, UUID.randomUUID()); }
        @Override public boolean consumeQuery(QueryUse use) { return false; }
    }
}
