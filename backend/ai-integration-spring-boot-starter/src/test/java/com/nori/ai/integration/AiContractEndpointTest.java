package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiRequestIdentityResolver;
import com.nori.ai.integration.api.AiToolContract;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties.BrowserCredential;
import com.nori.ai.integration.security.AiDelegationCodec;
import com.nori.ai.integration.security.AiIdentityService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

class AiContractEndpointTest {
    private static final String PATH = "/internal/ai/v1/contract";
    private static final int MAX_BODY_BYTES = 262_144;
    private static final int MAX_SCHEMA_LENGTH = 4096;
    private static final int SIZE_FIXTURE_ENTRIES = 32;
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
                assertThat(AiAccessDecisionProvider.digestOf(success.body()))
                        .isEqualTo("0eb97682f0029ac9e3981cd71611e84d72f695a8f0fe8dcd3d2b3da25d938b1d");
                var catalog = app.context.getBean(AiContractCatalog.class);
                assertThat(success.body()).isEqualTo(catalog.json());
                var contract = PhaseTwoFixtures.JSON.readTree(success.body());
                assertThat(Set.copyOf(contract.propertyNames()))
                        .isEqualTo(Set.of("version", "systemId", "reviewPermission", "tools", "contractDigest"));
                assertThat(contract.get("contractDigest").asString()).isEqualTo(catalog.digest());
                var query = app.send("GET", PATH + "?unexpected=1", new byte[0], "Authorization", "Bearer " + token);
                assertThat(query.statusCode()).isEqualTo(400);
                assertThat(PhaseTwoFixtures.JSON.readTree(query.body()).toString()).isEqualTo("{\"error\":\"INPUT_INVALID\"}");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 128})
    void hostPublishesSupportedToolAndDocumentCounts(int count) throws Exception {
        var credential = credential();
        try (var context = startHost(credential, registrations(count, 1, 1))) {
            assertThat(publishedToolCount(getContract(context, credential))).isEqualTo(count);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 129})
    void hostRejectsUnsupportedToolAndDocumentCounts(int count) throws Exception {
        var credential = credential();
        var registrations = registrations(count, 1, 1);
        assertThatThrownBy(() -> {
            try (var context = startHost(credential, registrations)) {
                assertThat(publishedToolCount(getContract(context, credential))).isEqualTo(count);
            }
        }).as("게시 불가 도구·구획 %s개는 기동 단계에서 거절되어야 합니다", count)
                .rootCause().isInstanceOf(IllegalStateException.class).hasMessageContaining("1~128");
    }

    @Test void hostPublishesExactMaximumCanonicalBody() throws Exception {
        var credential = credential();
        try (var context = startHost(credential, registrationsForBodySize(MAX_BODY_BYTES))) {
            var response = getContract(context, credential);
            assertThat(publishedToolCount(response)).isEqualTo(SIZE_FIXTURE_ENTRIES);
            assertThat(response.body()).hasSize(MAX_BODY_BYTES);
        }
    }

    @Test void hostRejectsCanonicalBodyOneByteOverMaximum() throws Exception {
        var credential = credential();
        var registrations = registrationsForBodySize(MAX_BODY_BYTES + 1);
        assertThatThrownBy(() -> {
            try (var context = startHost(credential, registrations)) {
                var response = getContract(context, credential);
                assertThat(publishedToolCount(response)).isEqualTo(SIZE_FIXTURE_ENTRIES);
                assertThat(response.body()).hasSize(MAX_BODY_BYTES + 1);
            }
        }).as("262145바이트 정규 응답은 기동 단계에서 거절되어야 합니다")
                .rootCause().isInstanceOf(IllegalStateException.class).hasMessageContaining("262144");
    }

    @Test void relayWithoutGatewayTokenKeepsEmptyCatalogAndReturnsUnauthorized() throws Exception {
        try (var context = startHost(null, registrations(0, 1, 1))) {
            var catalog = context.getBean(AiContractCatalog.class);
            assertThat(PhaseTwoFixtures.JSON.readTree(catalog.json()).get("tools").size()).isZero();
            assertThat(catalog.permissionCodes()).containsExactly("AI_REVIEW");
            var codec = context.getBean(AiDelegationCodec.class);
            assertThat(Base64.getUrlDecoder().decode(codec.issue("subject_1", Set.of()))[25]).isZero();
            var response = getContract(context, credential());
            assertThat(response.statusCode()).isEqualTo(401);
            assertThat(PhaseTwoFixtures.JSON.readTree(response.body()).toString()).isEqualTo("{\"error\":\"SERVICE_AUTH_INVALID\"}");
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

    private record Credential(Path file, String token) {}

    private Credential credential() throws Exception {
        String token = UUID.randomUUID().toString();
        return new Credential(Files.writeString(directory.resolve("broker-internal"), token), token);
    }

    private record Registrations(List<AiToolRegistration> tools, List<AiDocumentScopeRegistration> documents) {}

    private static Registrations registrations(int count, int schemaLength, int lastOutputLength) {
        var tools = new ArrayList<AiToolRegistration>();
        var documents = new ArrayList<AiDocumentScopeRegistration>();
        for (int index = 0; index < count; index++) {
            int outputLength = index == count - 1 ? lastOutputLength : schemaLength;
            var contract = new AiToolContract("i".repeat(schemaLength), "o".repeat(outputLength), Set.of("AI_READ"));
            if (index % 2 == 0) {
                tools.add(AiToolRegistration.of("example.read." + index, contract, call -> AiToolResultBoundaryTest.success()));
            } else {
                documents.add(new AiDocumentScopeRegistration("document.fixture." + index, contract));
            }
        }
        return new Registrations(tools, documents);
    }

    private static Registrations registrationsForBodySize(int bytes) {
        var small = registrations(SIZE_FIXTURE_ENTRIES, 1, 1);
        int baseBytes = new AiContractCatalog("Example_1", "AI_REVIEW", small.tools(), small.documents()).json().length;
        // ASCII 스키마만 늘리므로 JSON의 나머지 바이트와 64자리 계약 지문 길이는 그대로다.
        int otherSchemaGrowth = (2 * SIZE_FIXTURE_ENTRIES - 1) * (MAX_SCHEMA_LENGTH - 1);
        int lastOutputLength = bytes - baseBytes - otherSchemaGrowth + 1;
        assertThat(lastOutputLength).isBetween(1, MAX_SCHEMA_LENGTH);
        return registrations(SIZE_FIXTURE_ENTRIES, MAX_SCHEMA_LENGTH, lastOutputLength);
    }

    private ConfigurableApplicationContext startHost(Credential credential, Registrations registrations) throws Exception {
        var properties = PhaseTwoFixtures.keys(directory, "http://127.0.0.1:1", BrowserCredential.HEADER, List.of("AI_REVIEW"))
                .properties();
        String prefix = "nori.ai.integration.";
        var settings = new LinkedHashMap<>(AiResourceBudgetTest.settings(properties));
        settings.put("server.address", "127.0.0.1");
        settings.put("server.port", 0);
        settings.put("logging.level.root", "WARN");
        settings.put("spring.main.banner-mode", "off");
        settings.put(prefix + "enabled", true);
        settings.put(prefix + "browser-credential", properties.browserCredential());
        settings.put(prefix + "system-id", properties.systemId());
        settings.put(prefix + "issuer", properties.issuer());
        settings.put(prefix + "gateway-base-url", properties.gatewayBaseUrl());
        settings.put(prefix + "service-token-file", properties.serviceTokenFile());
        settings.put(prefix + "actor-private-jwk-file", properties.actorPrivateJwkFile());
        settings.put(prefix + "delegation-key-file", properties.delegationKeyFile());
        settings.put(prefix + "review-permission", properties.reviewPermission());
        if (credential != null) settings.put(prefix + "gateway-token-file", credential.file());
        return new SpringApplicationBuilder(BoundaryHost.class).web(WebApplicationType.SERVLET).properties(settings)
                .initializers(context -> {
                    var factory = context.getBeanFactory();
                    registrations.tools().forEach(tool -> factory.registerSingleton(tool.toolId(), tool));
                    registrations.documents().forEach(document -> factory.registerSingleton(document.toolId(), document));
                }).run();
    }

    private static HttpResponse<byte[]> getContract(ConfigurableApplicationContext context, Credential credential) throws Exception {
        int port = ((WebServerApplicationContext) context).getWebServer().getPort();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PATH))
                .header("Authorization", "Bearer " + credential.token()).GET().build();
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        }
    }

    private static int publishedToolCount(HttpResponse<byte[]> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        return PhaseTwoFixtures.JSON.readTree(response.body()).get("tools").size();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class BoundaryHost {
        @Bean AiRequestIdentityResolver resolver() { return request -> PhaseTwoFixtures.LOGGED_IN; }

        @Bean @Order(Ordered.LOWEST_PRECEDENCE) SecurityFilterChain business(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll()).build();
        }
    }
}
