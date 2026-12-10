package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties.BrowserCredential;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.security.AiIdentityService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AiContractEndpointTest {
    private static final String PATH = "/internal/ai/v1/contract";
    @TempDir Path directory;

    @AfterEach void reset() { PhaseTwoFixtures.reset(); }

    @Test void contractRequiresGatewayBearerAndIsNoStore() throws Exception {
        try (var gateway = new PhaseTwoFixtures.Gateway()) {
            var keys = PhaseTwoFixtures.keys(directory, gateway.base(), BrowserCredential.HEADER, List.of("AI_READ", "AI_REVIEW"));
            Path credential = directory.resolve("broker-internal");
            String token = UUID.randomUUID().toString();
            Files.writeString(credential, token);
            try (var app = app(keys, Map.of("nori.ai.integration.gateway-token-file", credential.toString()))) {
                var missing = app.send("GET", PATH, new byte[0]);
                assertThat(missing.statusCode()).isEqualTo(401);
                assertThat(PhaseTwoFixtures.JSON.readTree(missing.body()).toString()).isEqualTo("{\"error\":\"SERVICE_AUTH_INVALID\"}");
                assertThat(app.send("GET", PATH, new byte[0], "Authorization", "Bearer wrong").statusCode()).isEqualTo(401);
                var success = app.send("GET", PATH, new byte[0], "Authorization", "Bearer " + token);
                assertThat(success.statusCode()).isEqualTo(200);
                assertThat(success.headers().allValues("Cache-Control")).containsExactly("no-store");
                assertThat(success.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
                var catalog = app.context.getBean(AiContractCatalog.class);
                assertThat(success.body()).isEqualTo(catalog.json());
                var contract = PhaseTwoFixtures.JSON.readTree(success.body());
                assertThat(Set.copyOf(contract.propertyNames()))
                        .isEqualTo(Set.of("version", "systemId", "reviewPermission", "tools", "contractDigest"));
                assertThat(contract.get("contractDigest").asString()).isEqualTo(catalog.digest());
            }
        }
    }

    @Test void permissionCodesAreComputedFromContractAndReview() throws Exception {
        try (var gateway = new PhaseTwoFixtures.Gateway()) {
            var keys = PhaseTwoFixtures.keys(directory, gateway.base(), BrowserCredential.HEADER, List.of("AI_READ", "AI_REVIEW"));
            try (var app = app(keys, Map.of())) {
                assertThat(app.context.getBean(AiContractCatalog.class).permissionCodes()).containsExactly("AI_READ", "AI_REVIEW");
                var codec = app.context.getBean(AiDelegationCodec.class);
                // 위임 비트맵의 순서가 계약 권한 ∪ 검토 권한의 정렬 순서와 같아야 한다.
                assertThat(Base64.getUrlDecoder().decode(codec.issue("subject_1", Set.of("AI_REVIEW")))[25]).isEqualTo((byte) 0b10);
                assertThatThrownBy(() -> codec.issue("subject_1", Set.of("OTHER"))).isInstanceOf(AiIdentityService.Failure.class);
            }
            assertThatThrownBy(() -> app(keys, Map.of("nori.ai.integration.permission-codes[0]", "AI_READ")).close())
                    .rootCause().hasMessageContaining("permission-codes");
            assertThatThrownBy(() -> app(keys, Map.of("nori.ai.integration.tools[0].id", "example.read")).close())
                    .rootCause().hasMessageContaining("tools");
        }
    }

    private static PhaseTwoFixtures.App app(PhaseTwoFixtures.Keys keys, Map<String, Object> overrides) {
        return new PhaseTwoFixtures.App(keys, overrides, null);
    }
}
