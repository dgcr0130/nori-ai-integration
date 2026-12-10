package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.security.AiActorSigner;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.web.AiAccessDecisionController;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** 3.10 공유 골든 픽스처의 바이트를 스타터 직렬화·판정 결과와 대조한다. */
class ProtocolFixtureTest {
    private static final Map<String, String> DIGESTS = Map.of(
            "contract-s1.json", "d2f2edf9af0d55750785782bc42064a06b902c6dbf02ac8d3233064c06d076b0",
            "decision-request.json", "de37706bf401a22c8e7287dd73ad7728b6c533d2af21ce1ffdc30973eefde0cb",
            "decision-response-allow.json", "2b741a7490ca62d5b93a6da0965134e18858c64cc4162de86382281226044618",
            "decision-response-mixed.json", "f81ba3ef6f69d7d5fec4cbbca821b711d1afa362c546ff5401a68a8d6caa8938",
            "decision-response-unavailable.json", "3d7470af2613a15adfb2e1478f15ca91a40721f1307e2d1b765ec9eb877ef634");
    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");
    private static final UUID DECISION = UUID.fromString("00000000-0000-4000-8000-000000000003");
    @TempDir Path directory;

    static byte[] fixture(String name) throws IOException {
        try (var input = ProtocolFixtureTest.class.getResourceAsStream("/protocol-v2/" + name)) {
            if (input == null) throw new AssertionError("공유 픽스처가 없습니다: " + name);
            return input.readAllBytes();
        }
    }

    static AiContractCatalog s1() {
        return new AiContractCatalog("S1", "R_REVIEW",
                List.of(AiToolRegistration.of("a.read", new AiToolContract("resource:string", "value:string", Set.of("R_READ")),
                        call -> AiToolResultBoundaryTest.success())),
                List.of(new AiDocumentScopeRegistration("document.x", new AiToolContract("document.x.v1", "permission.v1", Set.of("R_DOC")))));
    }

    @Test void fixturesMatchSharedDigests() throws Exception {
        for (var entry : DIGESTS.entrySet()) {
            assertThat(AiAccessDecisionProvider.digestOf(fixture(entry.getKey()))).as(entry.getKey()).isEqualTo(entry.getValue());
        }
    }

    @Test void contractJsonMatchesGoldenBytes() throws Exception {
        assertThat(new String(s1().json(), StandardCharsets.UTF_8))
                .isEqualTo(new String(fixture("contract-s1.json"), StandardCharsets.UTF_8));
    }

    @Test void decisionResponsesMatchGoldenBytes() throws Exception {
        var cases = Map.of("decision-response-allow.json", provider(List.of("ALLOW", "ALLOW", "ALLOW")),
                "decision-response-mixed.json", provider(List.of("ALLOW", "DENY", "UNKNOWN")),
                "decision-response-unavailable.json", failing());
        for (var entry : cases.entrySet()) {
            var wiring = wiring(entry.getValue());
            byte[] template = fixture("decision-request.json");
            String placeholder = PhaseTwoFixtures.JSON.readTree(template).get("delegationId").asString();
            String delegation = wiring.codec().issue("1001", Set.of("R_DOC", "R_READ"));
            var request = new MockHttpServletRequest("POST", AiAccessDecisionController.PATH);
            request.setContentType("application/json");
            request.addHeader("Authorization", "Bearer " + wiring.token());
            request.addHeader("X-Request-Id", "00000000-0000-4000-8000-000000000001");
            request.addHeader("X-Actor-Subject", "1001");
            request.addHeader("X-Delegation-Id", delegation);
            request.setContent(new String(template, StandardCharsets.UTF_8).replace(placeholder, delegation).getBytes(StandardCharsets.UTF_8));
            var response = new MockHttpServletResponse();
            wiring.endpoint().handle(request, response);
            assertThat(response.getStatus()).as(entry.getKey()).isEqualTo(200);
            assertThat(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8)).as(entry.getKey())
                    .isEqualTo(new String(fixture(entry.getKey()), StandardCharsets.UTF_8));
        }
    }

    private record Wiring(AiAccessDecisionController endpoint, AiDelegationCodec codec, String token) {}

    private Wiring wiring(AiAccessDecisionProvider provider) throws Exception {
        var source = PhaseTwoFixtures.keys(directory.resolve(UUID.randomUUID().toString()), "http://127.0.0.1:1",
                AiIntegrationProperties.BrowserCredential.HEADER, List.of("R_DOC", "R_READ", "R_REVIEW")).properties();
        Path credential = source.delegationKeyFile().resolveSibling("broker-internal");
        String token = UUID.randomUUID().toString();
        Files.writeString(credential, token);
        var properties = new AiIntegrationProperties(true, source.browserCredential(), "S1", source.issuer(),
                source.gatewayBaseUrl(), source.serviceTokenFile(), source.actorPrivateJwkFile(), credential, source.delegationKeyFile(), "R_REVIEW");
        var clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var catalog = s1();
        var codec = new AiDelegationCodec(properties, catalog, clock);
        var actor = new AiActorSigner(properties, catalog, codec, clock);
        return new Wiring(new AiAccessDecisionController(properties, codec, actor, provider, catalog, clock), codec, token);
    }

    private static AiAccessDecisionProvider provider(List<String> verdicts) {
        return new AiAccessDecisionProvider() {
            @Override public Decision decide(Request request) {
                return new Decision(verdicts.stream().map(Verdict::valueOf).toList(), 7, DECISION);
            }
            @Override public boolean consumeQuery(QueryUse use) { return false; }
        };
    }

    private static AiAccessDecisionProvider failing() {
        return new AiAccessDecisionProvider() {
            @Override public Decision decide(Request request) { throw new IllegalStateException("제공자 장애 대역"); }
            @Override public boolean consumeQuery(QueryUse use) { return false; }
        };
    }
}
