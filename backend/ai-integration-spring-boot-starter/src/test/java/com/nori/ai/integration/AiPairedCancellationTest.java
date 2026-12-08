package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;
import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.api.AiRequestIdentityResolver;
import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.config.AiRuntimeResources;
import com.nori.ai.integration.security.AiDelegationCodec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import tools.jackson.databind.json.JsonMapper;

class AiPairedCancellationTest {
    static final Set<String> PERMISSIONS = Set.of("EQP_READ", "MODEL_READ");
    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.ON_SUCCESS) Path directory;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class Host {
        @Bean SmartInitializingSingleton noDatabase(AiRuntimeResources resources) { return resources::verifyDatabaseNotUsed; }
        @Bean AiRequestIdentityResolver resolver() { return request -> new AiRequestIdentity(false, null, Set.of()); }
        @Bean AiAccessDecisionProvider access() { return new Policy(); }
        @Bean AiToolRegistration registration(Calls calls) {
            return AiToolRegistration.of("example.read", call -> {
                calls.subjects.add(call.subject());
                if (call.subject().equals("after")) calls.waitForRelease();
                return new AiToolResult(AiToolResult.Status.SUCCESS,
                        List.of(new AiToolItem("row:1", "시험 자료", Map.of("value", "actual-java"), null)),
                        List.of(), List.of(), new AiToolResult.RetentionMeta(List.of(), List.of()));
            });
        }
        @Bean @Order(Ordered.LOWEST_PRECEDENCE) SecurityFilterChain business(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(auth -> auth.anyRequest().denyAll()).build();
        }
    }

    static final class Calls {
        final Set<String> subjects = ConcurrentHashMap.newKeySet();
        final Path directory;

        Calls(Path directory) { this.directory = directory; }

        void waitForRelease() {
            try { Files.createFile(directory.resolve("remote-received")); }
            catch (java.io.IOException failure) { throw new java.io.UncheckedIOException(failure); }
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(8))
                    .until(() -> Files.exists(directory.resolve("remote-release")));
        }
    }

    static final class Policy implements AiAccessDecisionProvider {
        final Map<UUID, Request> grants = new ConcurrentHashMap<>();
        @Override public Contract contract(String tool) {
            return tool.equals("example.read") ? new Contract("resource:string", "value:string", PERMISSIONS) : null;
        }
        @Override public Decision decide(Request request) {
            UUID id = UUID.randomUUID();
            if (request.purpose().sends()) grants.put(id, request);
            return new Decision(Verdict.ALLOW, 1, id);
        }
        @Override public boolean consumeQuery(QueryUse use) {
            var request = grants.get(use.decisionId());
            return request != null && request.jobId().equals(use.jobId()) && request.subject().equals(use.subject())
                    && request.permissionDigest().equals(use.permissionDigest()) && request.inputDigest().equals(use.inputDigest())
                    && request.scopes().getFirst().resourceId().equals(use.arguments().get("resource"))
                    && grants.remove(use.decisionId(), request);
        }
    }

    @Test
    void actualBrokerCancellationAndProtocol1UseTheRunningSpringHost() throws Exception {
        Assumptions.assumeTrue(System.getenv("NORI_BROKER_TEST_APP_DSN") != null,
                "격리 브로커 PostgreSQL 연결 정보를 주입합니다.");
        Path broker = Path.of(System.getProperty("nori.broker.test.root"));
        Path python = Path.of(System.getenv().getOrDefault("NORI_PAIRED_PYTHON",
                broker.resolve(System.getProperty("os.name").startsWith("Windows") ? ".venv/Scripts/python.exe" : ".venv/bin/python").toString()));
        assertThat(python).exists();
        var calls = new Calls(directory);
        Path credential = directory.resolve("broker-internal");
        Files.writeString(credential, UUID.randomUUID().toString());
        var original = PhaseTwoFixtures.keys(directory.resolve("keys"), "http://127.0.0.1:1",
                AiIntegrationProperties.BrowserCredential.HEADER, PERMISSIONS.stream().sorted().toList()).properties();
        var properties = new AiIntegrationProperties(true, original.browserCredential(), "system-a", "urn:broker-tests:system-a",
                original.gatewayBaseUrl(), original.serviceTokenFile(), original.actorPrivateJwkFile(), credential,
                original.delegationKeyFile(), PERMISSIONS.stream().sorted().toList(), "EQP_READ",
                List.of(new AiIntegrationProperties.Tool("example.read", PERMISSIONS.stream().sorted().toList())));
        var budget = AiResourceBudgetTest.budget(properties, 100, 20, 8, 0);
        var protocol1 = new AiIntegrationProperties(true, budget.browserCredential(), budget.systemId(), budget.issuer(),
                budget.gatewayBaseUrl(), budget.serviceTokenFile(), budget.actorPrivateJwkFile(), budget.gatewayTokenFile(),
                budget.delegationKeyFile(), budget.permissionCodes(), budget.reviewPermission(), budget.tools(), budget.sse(),
                budget.rpc(), budget.tool(), budget.database(), null,
                new AiIntegrationProperties.Control(1, 1, 1, 65536, 212992, 4096, 2000));
        var values = new LinkedHashMap<String, Object>(AiResourceBudgetTest.settings(budget));
        values.put("nori.ai.integration.control.query-protocol-version", 1);
        values.put("nori.ai.integration.runtime.relay-payload-sha256", AiRuntimeResources.payloadHash(protocol1));
        String revision = "paired-" + UUID.randomUUID();
        values.put("nori.ai.host.registration-revision", revision);
        values.put("server.address", "127.0.0.1");
        values.put("server.port", 0);
        values.put("logging.level.root", "WARN");
        values.put("spring.main.banner-mode", "off");
        String prefix = "nori.ai.integration.";
        values.put(prefix + "enabled", true);
        values.put(prefix + "system-id", properties.systemId());
        values.put(prefix + "issuer", properties.issuer());
        values.put(prefix + "gateway-base-url", properties.gatewayBaseUrl());
        values.put(prefix + "service-token-file", properties.serviceTokenFile());
        values.put(prefix + "actor-private-jwk-file", properties.actorPrivateJwkFile());
        values.put(prefix + "gateway-token-file", properties.gatewayTokenFile());
        values.put(prefix + "delegation-key-file", properties.delegationKeyFile());
        values.put(prefix + "permission-codes[0]", "EQP_READ");
        values.put(prefix + "permission-codes[1]", "MODEL_READ");
        values.put(prefix + "review-permission", "EQP_READ");
        values.put(prefix + "tools[0].id", "example.read");
        values.put(prefix + "tools[0].required-permissions[0]", "EQP_READ");
        values.put(prefix + "tools[0].required-permissions[1]", "MODEL_READ");
        try (var context = new SpringApplicationBuilder(Host.class).web(WebApplicationType.SERVLET).properties(values)
                .initializers(app -> app.getBeanFactory().registerSingleton("fixtureCalls", calls)).run()) {
            int port = ((WebServerApplicationContext) context).getWebServer().getPort();
            var codec = context.getBean(AiDelegationCodec.class);
            Path delegations = directory.resolve("delegations.json");
            Files.writeString(delegations, JsonMapper.builder().build().writeValueAsString(Map.of(
                    "before", codec.issue("before", PERMISSIONS), "after", codec.issue("after", PERMISSIONS),
                    "healthy", codec.issue("healthy", PERMISSIONS))));
            String legacyPath = System.getenv("NORI_LEGACY_STARTER_JAR");
            String selection = legacyPath == null ? "java_protocol1" : "java_protocol1 or legacy_protocol1";
            var check = new ProcessBuilder(python.toString(), "-m", "pytest", "-q",
                    "tests/integration/test_host_protocol1.py", "-k", selection).directory(broker.toFile())
                    .redirectErrorStream(true).redirectOutput(directory.resolve("paired-output.log").toFile());
            check.environment().put("NORI_PAIRED_REGISTRATION_REVISION", revision);
            check.environment().put("NORI_PAIRED_HOST_URL", "http://127.0.0.1:" + port);
            check.environment().put("NORI_PAIRED_CREDENTIAL", credential.toString());
            check.environment().put("NORI_PAIRED_DELEGATIONS", delegations.toString());
            check.environment().put("NORI_PAIRED_MARKERS", directory.toString());
            if (legacyPath != null) {
                Path official = Path.of(legacyPath);
                assertThat(AiAccessDecisionProvider.digestOf(Files.readAllBytes(official)))
                        .isEqualTo("5a4188fc8c2c9c8645a8f04d2113535566593f7e608f88721fbd535f99a4f4b0");
                var launch = new java.util.ArrayList<String>();
                launch.add(official.toString());
                for (String entry : System.getProperty("ai.integration.test.classpath")
                        .split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
                    String normalized = entry.replace('\\', '/');
                    if (normalized.endsWith("/ai-integration-spring-boot-starter/build/classes/java/main")
                            || normalized.endsWith("/ai-integration-spring-boot-starter/build/resources/main")
                            || normalized.contains("ai-integration-spring-boot-starter-1.0.8")) continue;
                    launch.add(entry);
                }
                Path javaArguments = directory.resolve("legacy-java.args");
                String classpath = String.join(java.io.File.pathSeparator, launch).replace("\\", "\\\\");
                Files.writeString(javaArguments, "-cp\n\"" + classpath + "\"\n" + Phase3LegacyHost.class.getName() + "\n");
                check.environment().put("NORI_LEGACY_JAVA_ARGS", javaArguments.toString());
                check.environment().put("NORI_LEGACY_ACTOR_JWK", original.actorPrivateJwkFile().toString());
                check.environment().put("NORI_LEGACY_DELEGATION_KEY", original.delegationKeyFile().toString());
            }
            check.command().add("--tb=short");
            var process = check.start();
            try {
                assertThat(process.waitFor(legacyPath == null ? 55 : 100, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).as("브로커 pytest 결과 %s", directory.resolve("paired-output.log")).isZero();
                assertThat(calls.subjects).containsExactlyInAnyOrder("after", "healthy");
            } finally { if (process.isAlive()) process.destroy(); }
        }
    }
}
