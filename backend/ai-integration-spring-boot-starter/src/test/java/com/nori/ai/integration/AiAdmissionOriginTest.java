package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.nori.ai.integration.admission.AiAdmissionOriginStore;
import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.config.AiIntegrationProperties.BrowserCredential;
import com.nori.ai.integration.web.AiAdmissionOriginController;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

class AiAdmissionOriginTest {
    @TempDir Path directory;
    private static final String QUERY = "/v1/query";
    private static final String MESSAGE = "/v1/conversations/00000000-0000-0000-0000-000000000001/messages";
    private static final String BODY = "{\"query\":\"  설비\\t상태  \",\"options\":{\"allowTools\":false,\"allowKnowledge\":null}}";
    private static final String REQUIRED = "ADMISSION_ORIGIN_REQUIRED";
    private static final String CONFLICT = "IDEMPOTENCY_KEY_CONFLICT";
    private static final String PREFIX = "nori.ai.integration.admission-origin.";
    private static final String TEST_KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private final TestStore store = new TestStore();
    private PhaseTwoFixtures.Gateway gateway;
    private PhaseTwoFixtures.Keys keys;

    @BeforeEach void start() throws Exception {
        PhaseTwoFixtures.reset();
        gateway = new PhaseTwoFixtures.Gateway();
        keys = PhaseTwoFixtures.keys(directory, gateway.base(), BrowserCredential.COOKIE, List.of("AI_READ", "AI_REVIEW"));
    }

    @AfterEach void stop() {
        gateway.close();
        PhaseTwoFixtures.reset();
        PhaseTwoFixtures.assertNoThreads();
    }

    @Test void loginAndCsrfPrecedeIssuanceAndOnlyTheBrowserQuestionReachesUpstream() throws Exception {
        try (var host = host(7, TEST_KEY, store)) {
            var browser = new Browser(host);
            assertThat(browser.session.get("admissionOriginEpoch").asString()).isEqualTo("7");
            String payload = issuance("same_nonce", MESSAGE, BODY);
            assertThat(host.send("POST", AiAdmissionOriginController.PATH, bytes(payload)).statusCode()).isEqualTo(403);
            PhaseTwoFixtures.IDENTITY.set(request -> new AiRequestIdentity(false, null, Set.of()));
            assertThat(browser.post(AiAdmissionOriginController.PATH, payload).statusCode()).isEqualTo(401);
            PhaseTwoFixtures.reset();
            var stale = browser.post(AiAdmissionOriginController.PATH, payload, AiAdmissionOriginController.EPOCH_HEADER, "6");
            failure(stale, REQUIRED);
            assertThat(store.rows).isEmpty();
            JsonNode receipt = success(browser.post(AiAdmissionOriginController.PATH, payload,
                    AiAdmissionOriginController.EPOCH_HEADER, "7"), 200);
            assertThat(receipt.size()).isEqualTo(2);
            assertThat(UUID.fromString(receipt.get("idempotencyKey").asString())).isNotNull();
            assertThat(store.rows).hasSize(1);
            assertThat(gateway.requests).isEmpty();
            var normalized = "{\"options\":{\"allowKnowledge\":null,\"allowTools\":false},\"query\":\"설비 상태\"}";
            assertThat(browser.query(MESSAGE, normalized, receipt).statusCode()).isEqualTo(202);
            assertThat(gateway.requests).hasSize(1);
            var forwarded = gateway.requests.getFirst();
            assertThat(forwarded.path()).isEqualTo(MESSAGE);
            assertThat(forwarded.body()).isEqualTo(bytes(normalized));
            assertThat(forwarded.header("Idempotency-Key")).isEqualTo(receipt.get("idempotencyKey").asString());
            assertThat(forwarded.header(AiAdmissionOriginController.PROOF_HEADER)).isNull();
            assertThat(forwarded.header(AiAdmissionOriginController.EPOCH_HEADER)).isNull();
        }
    }

    @Test void twoHostsReuseOneReceiptAndExpiredProofCannotMoveToANewEpoch() throws Exception {
        JsonNode original;
        try (var host = host(7, TEST_KEY, store); var replica = host(7, TEST_KEY, store)) {
            var first = new Browser(host);
            var second = new Browser(replica);
            String request = issuance("shared", QUERY, BODY);
            try (var tasks = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                var left = tasks.submit(() -> first.post(AiAdmissionOriginController.PATH, request));
                var right = tasks.submit(() -> second.post(AiAdmissionOriginController.PATH, request));
                original = success(left.get(), 200);
                assertThat(success(right.get(), 200)).isEqualTo(original);
            }
            assertThat(store.rows).hasSize(1);
            assertThat(gateway.requests).isEmpty();
            failure(second.post(AiAdmissionOriginController.PATH, issuance("shared", QUERY, "{\"query\":\"다른 질문\"}")), CONFLICT);
            assertThat(second.query(QUERY, BODY, original).statusCode()).isEqualTo(202);

            store.epoch = 8;
            failure(first.query(QUERY, BODY, original), REQUIRED);
            failure(first.post(AiAdmissionOriginController.PATH, request), REQUIRED);
        }
        try (var updated = host(8, TEST_KEY, store)) {
            var browser = new Browser(updated);
            failure(browser.query(QUERY, BODY, original), REQUIRED);
            var newer = success(browser.post(AiAdmissionOriginController.PATH, issuance("shared", QUERY, BODY)), 200);
            assertThat(newer).isNotEqualTo(original);
            assertThat(store.rows).hasSize(2);
            assertThat(gateway.requests).hasSize(1);
        }
    }

    @Test void mismatchedRequestUsesConflictOnlyAfterProofAuthenticates() throws Exception {
        try (var host = host(7, TEST_KEY, store)) {
            var browser = new Browser(host);
            failure(browser.post("/api/ai" + QUERY, BODY, "Idempotency-Key", "old-key"), REQUIRED);
            var receipt = success(browser.post(AiAdmissionOriginController.PATH, issuance("saved", QUERY, BODY)), 200);
            String key = receipt.get("idempotencyKey").asString();
            String proof = receipt.get("originProof").asString();
            String forged = proof.substring(0, 37) + (proof.charAt(37) == 'A' ? "B" : "A") + proof.substring(38);
            failure(browser.post("/api/ai" + QUERY, BODY, "Idempotency-Key", key,
                    AiAdmissionOriginController.PROOF_HEADER, forged), REQUIRED);
            failure(browser.post("/api/ai" + QUERY, BODY, "Idempotency-Key", "different",
                    AiAdmissionOriginController.PROOF_HEADER, proof), CONFLICT);
            failure(browser.query("/v1/analyses", BODY, receipt), CONFLICT);
            failure(browser.query(QUERY, "{\"query\":\"설비 상태\",\"options\":{\"allowTools\":false}}", receipt), CONFLICT);
            failure(browser.query(QUERY, "{\"query\":\"설비 상태\",\"options\":{\"allowTools\":false,\"allowKnowledge\":false}}", receipt), CONFLICT);
            failure(browser.query(QUERY, "{\"query\":\"설비 상태\",\"subject\":\"다른 사용자\"}", receipt), CONFLICT);
            failure(browser.query(QUERY, "{}", receipt), CONFLICT);

            PhaseTwoFixtures.IDENTITY.set(request -> new AiRequestIdentity(true, "another_subject", Set.of("AI_READ")));
            failure(browser.query(QUERY, BODY, receipt), REQUIRED);
            PhaseTwoFixtures.reset();
            store.unavailable = true;
            failure(browser.query(QUERY, BODY, receipt), REQUIRED);
            failure(browser.post(AiAdmissionOriginController.PATH, issuance("saved", QUERY, BODY)), REQUIRED);
            assertThat(gateway.requests).isEmpty();
        }
    }

    @Test void absentSigningKeyAndStoreCloseOnlyProtectedQuestions() throws Exception {
        for (PhaseTwoFixtures.App host : List.of(host(7, "", store), host(7, TEST_KEY, null))) {
            try (host) {
                var browser = new Browser(host);
                failure(browser.post(AiAdmissionOriginController.PATH, issuance("new", QUERY, BODY)), REQUIRED);
                failure(browser.post("/api/ai" + QUERY, BODY), REQUIRED);
                assertThat(gateway.requests).isEmpty();
                assertThat(host.send("GET", "/api/ai/v1/analyses/test", new byte[0]).statusCode()).isEqualTo(202);
                assertThat(gateway.requests.removeFirst().path()).isEqualTo("/v1/analyses/test");
            }
        }
    }

    private PhaseTwoFixtures.App host(long epoch, String key, AiAdmissionOriginStore ledger) {
        return new PhaseTwoFixtures.App(keys.properties(),
                Map.of(PREFIX + "enabled", true, PREFIX + "epoch", epoch, PREFIX + "signing-key", key), ledger);
    }

    private static String issuance(String nonce, String path, String body) {
        return "{\"nonce\":\"" + nonce + "\",\"path\":\"" + path + "\",\"body\":" + body + "}";
    }
    private static byte[] bytes(String body) { return body.getBytes(StandardCharsets.UTF_8); }
    private static JsonNode success(HttpResponse<byte[]> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        return PhaseTwoFixtures.JSON.readTree(response.body());
    }

    private static void failure(HttpResponse<byte[]> response, String code) {
        var body = success(response, 409);
        assertThat(body.size()).isEqualTo(2);
        assertThat(body.get("error").asString()).isEqualTo(code);
        if (REQUIRED.equals(code)) {
            assertThat(body.get("message").asString()).isEqualTo(
                    "화면을 새로고침해 주세요. 접수 여부를 확인하지 못한 이전 질문은 다시 보내지 않습니다.");
        }
    }

    private static final class Browser {
        final PhaseTwoFixtures.App host;
        final JsonNode session;
        final String cookie;
        final String csrf;

        Browser(PhaseTwoFixtures.App host) throws Exception {
            this.host = host;
            var response = host.send("GET", "/api/ai/session", new byte[0]);
            session = success(response, 200);
            cookie = response.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
            csrf = session.get("csrf").get("token").asString();
        }

        HttpResponse<byte[]> post(String path, String body, String... custom) throws Exception {
            var headers = new ArrayList<>(List.of("Cookie", cookie, "X-Nori-AI-CSRF", csrf, "Content-Type", "application/json"));
            headers.addAll(List.of(custom));
            return host.send("POST", path, bytes(body), headers.toArray(String[]::new));
        }

        HttpResponse<byte[]> query(String path, String body, JsonNode receipt) throws Exception {
            return post("/api/ai" + path, body, "Idempotency-Key", receipt.get("idempotencyKey").asString(),
                    AiAdmissionOriginController.PROOF_HEADER, receipt.get("originProof").asString());
        }
    }

    private static final class TestStore implements AiAdmissionOriginStore {
        private record IssuanceId(long epoch, String system, String subject, String nonce) {}
        final Map<IssuanceId, Issuance> rows = new HashMap<>();
        volatile long epoch = 7;
        volatile boolean unavailable;

        @Override public synchronized Optional<Issuance> issue(long expected, String system, String subject, String nonce,
                Issuance candidate) {
            if (unavailable) throw new IllegalStateException("원장 조회 불가");
            if (expected != epoch) return Optional.empty();
            return Optional.of(rows.computeIfAbsent(new IssuanceId(epoch, system, subject, nonce), ignored -> candidate));
        }

        @Override public synchronized Optional<Issuance> find(long expected, String system, String subject,
                String idempotencyKey) {
            if (unavailable) throw new IllegalStateException("원장 조회 불가");
            if (expected != epoch) return Optional.empty();
            return rows.entrySet().stream().filter(row -> row.getKey().epoch() == expected
                    && row.getKey().system().equals(system) && row.getKey().subject().equals(subject))
                    .map(Map.Entry::getValue).filter(issued -> issued.idempotencyKey().equals(idempotencyKey)).findFirst();
        }
    }
}