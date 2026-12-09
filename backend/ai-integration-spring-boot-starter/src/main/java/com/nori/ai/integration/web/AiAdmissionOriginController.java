package com.nori.ai.integration.web;

import com.nori.ai.integration.admission.AiAdmissionOriginStore;
import com.nori.ai.integration.admission.AiAdmissionOriginStore.Issuance;
import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.observability.AiRequestLog;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;

public final class AiAdmissionOriginController {
    public static final String PATH = "/api/ai/admission-origin";
    public static final String PROOF_HEADER = "X-Nori-AI-Admission-Origin";
    public static final String EPOCH_HEADER = "X-Nori-AI-Admission-Epoch";
    private static final Pattern MESSAGE_PATH = Pattern.compile("/v1/conversations/[A-Za-z0-9_-]+/messages");
    private static final Pattern NONCE = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Pattern PROOF = Pattern.compile(
            "([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})\\.[A-Za-z0-9_-]{43}");
    private static final Pattern QUERY_SPACES = Pattern.compile("\\s+");
    private static final String HMAC = "HmacSHA256";
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private final AiIntegrationProperties.AdmissionOrigin settings;
    private final String system;
    private final AiAdmissionOriginStore store;
    private final SecretKeySpec key;

    public AiAdmissionOriginController(AiIntegrationProperties properties, AiAdmissionOriginStore store) {
        settings = properties.admissionOrigin();
        system = properties.systemId();
        this.store = store;
        key = settings.enabled() ? signingKey(settings.signingKey()) : null;
    }

    public boolean enabled() { return settings.enabled(); }

    public String epoch() { return enabled() ? Long.toString(settings.epoch()) : null; }

    public static boolean issuanceRequest(HttpServletRequest request) {
        return "POST".equals(request.getMethod()) && PATH.equals(AiBrowserController.path(request));
    }

    public static boolean questionPath(String path) {
        return "/v1/query".equals(path) || "/v1/analyses".equals(path) || MESSAGE_PATH.matcher(path).matches();
    }

    public void handle(HttpServletRequest request, HttpServletResponse response, AiRequestIdentity identity,
            AiRequestLog log) throws IOException {
        if (!enabled()) throw new Failure(404, "ROUTE_NOT_FOUND", "admission-origin");
        requireAvailable();
        var requestedEpochs = Collections.list(request.getHeaders(EPOCH_HEADER));
        if (!requestedEpochs.isEmpty() && !requestedEpochs.equals(List.of(epoch()))) throw originRequired();

        JsonNode input = read(request.getInputStream().readAllBytes());
        if (!input.isObject() || input.size() != 3) throw invalidInput();
        String nonce = requiredText(input.get("nonce"));
        String path = requiredText(input.get("path"));
        JsonNode body = input.get("body");
        if (!NONCE.matcher(nonce).matches() || path.length() > 256 || !questionPath(path) || body == null) {
            throw invalidInput();
        }
        AiBrowserController.guardIdentity(body);
        String fingerprint = fingerprint(body);
        String idempotencyKey = UUID.randomUUID().toString();
        String subject = identity.subject();
        var candidate = new Issuance(idempotencyKey, proof(subject, idempotencyKey, path, fingerprint), path, fingerprint);
        var issued = persisted(() -> store.issue(settings.epoch(), system, subject, nonce, candidate));
        validateStored(issued, subject);
        if (!path.equals(issued.path()) || !fingerprint.equals(issued.fingerprint())) throw conflict();

        response.setContentType("application/json");
        response.getOutputStream().write(JSON.writeValueAsBytes(Map.of(
                "idempotencyKey", issued.idempotencyKey(), "originProof", issued.originProof())));
        log.record("admission-origin", 200, null, null, null);
    }

    public Issuance verifyProof(HttpServletRequest request, AiRequestIdentity identity, String target) {
        requireAvailable();
        var proofs = Collections.list(request.getHeaders(PROOF_HEADER));
        if (proofs.size() != 1) throw originRequired();
        var matcher = PROOF.matcher(proofs.getFirst());
        if (!matcher.matches()) throw originRequired();
        String subject = identity.subject();
        String proofKey = matcher.group(1);
        var issued = persisted(() -> store.find(settings.epoch(), system, subject, proofKey));
        if (!proofKey.equals(issued.idempotencyKey()) || !equalProof(issued.originProof(), proofs.getFirst())) {
            throw originRequired();
        }
        validateStored(issued, subject);

        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (!keys.equals(List.of(issued.idempotencyKey())) || !target.equals(issued.path())
                || request.getQueryString() != null) throw conflict();
        return issued;
    }

    public void verifyInput(Issuance issued, byte[] body) {
        final String received;
        try {
            received = fingerprint(read(body));
        } catch (Failure failed) {
            if (!"INPUT_INVALID".equals(failed.code())) throw failed;
            throw conflict();
        }
        if (!issued.fingerprint().equals(received)) throw conflict();
    }

    private void requireAvailable() {
        if (settings.epoch() <= 0 || key == null || store == null) throw originRequired();
    }

    private static Issuance persisted(Supplier<Optional<Issuance>> readIssuance) {
        final Optional<Issuance> issuance;
        try {
            issuance = readIssuance.get();
        } catch (RuntimeException unavailable) {
            // 원장 예외에는 접수 식별자나 DB 정보가 들어갈 수 있어 외부와 로그에 그대로 남기지 않는다.
            throw originRequired();
        }
        if (issuance == null) throw originRequired();
        return issuance.orElseThrow(AiAdmissionOriginController::originRequired);
    }

    private void validateStored(Issuance issued, String subject) {
        if (issued.idempotencyKey() == null || issued.path() == null || issued.fingerprint() == null) throw originRequired();
        if (!equalProof(issued.originProof(),
                proof(subject, issued.idempotencyKey(), issued.path(), issued.fingerprint()))) throw originRequired();
    }

    private String proof(String subject, String keyId, String path, String fingerprint) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(key);
            byte[] binding = JSON.writeValueAsBytes(List.of(
                    "nori-ai-admission-origin-v1", settings.epoch(), system, subject, keyId, path, fingerprint));
            return keyId + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(mac.doFinal(binding));
        } catch (GeneralSecurityException unavailable) {
            throw originRequired();
        }
    }

    private static boolean equalProof(String expected, String supplied) {
        return expected != null && supplied != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII), supplied.getBytes(StandardCharsets.US_ASCII));
    }

    private static SecretKeySpec signingKey(String value) {
        if (value == null) return null;
        try {
            byte[] bytes = Base64.getDecoder().decode(value.strip());
            return bytes.length >= 32 ? new SecretKeySpec(bytes, HMAC) : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static JsonNode read(byte[] input) {
        try {
            var node = JSON.readTree(input);
            if (node == null) throw invalidInput();
            return node;
        } catch (tools.jackson.core.JacksonException invalid) {
            throw invalidInput();
        }
    }

    private static String fingerprint(JsonNode input) {
        if (!input.isObject()) throw invalidInput();
        String query = requiredText(input.get("query"));
        var body = (tools.jackson.databind.node.ObjectNode) canonical(input);
        // 공개 v1 질문의 공백 정규화와 일치시키면서 선택 필드의 부재, null, 값은 구분한다.
        body.put("query", QUERY_SPACES.matcher(query.strip()).replaceAll(" "));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(body)));
        } catch (GeneralSecurityException unavailable) {
            throw originRequired();
        }
    }

    private static JsonNode canonical(JsonNode value) {
        var factory = JsonNodeFactory.instance;
        if (value.isObject()) {
            var object = factory.objectNode();
            value.properties().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(field -> object.set(field.getKey(), canonical(field.getValue())));
            return object;
        }
        if (value.isArray()) {
            var array = factory.arrayNode();
            value.forEach(item -> array.add(canonical(item)));
            return array;
        }
        return value;
    }

    private static String requiredText(JsonNode value) {
        if (value == null || !value.isString() || value.asString().isBlank()) throw invalidInput();
        return value.asString();
    }

    private static Failure originRequired() { return new Failure(409, "ADMISSION_ORIGIN_REQUIRED", "admission-origin"); }
    private static Failure conflict() { return new Failure(409, "IDEMPOTENCY_KEY_CONFLICT", "admission-origin"); }
    private static Failure invalidInput() { return new Failure(400, "INPUT_INVALID", "admission-origin"); }
}