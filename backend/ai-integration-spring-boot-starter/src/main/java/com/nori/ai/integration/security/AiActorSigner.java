package com.nori.ai.integration.security;

import com.nori.ai.integration.api.AiRequestIdentity;
import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.ai.integration.config.AiIntegrationProperties;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.time.Instant;
import java.util.Set;
import java.util.TreeSet;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPrivateKeySpec;
import java.time.Clock;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

public final class AiActorSigner {
    private final AiIntegrationProperties properties;
    private final java.util.List<String> table;
    private final AiDelegationCodec delegations;
    private final Clock clock;
    private final PrivateKey key;
    private final PublicKey publicKey;
    private final String kid;
    private final JsonMapper json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    public AiActorSigner(AiIntegrationProperties properties, AiContractCatalog catalog, AiDelegationCodec delegations, Clock clock) {
        this.table = catalog.permissionCodes();
        this.properties = properties;
        this.delegations = delegations;
        this.clock = clock;
        try {
            var jwk = json.readTree(Files.readString(properties.actorPrivateJwkFile()));
            kid = jwk.get("kid").asString();
            var parameters = AlgorithmParameters.getInstance("EC");
            parameters.init(new ECGenParameterSpec("secp256r1"));
            var curve = parameters.getParameterSpec(ECParameterSpec.class);
            var factory = KeyFactory.getInstance("EC");
            key = factory.generatePrivate(new ECPrivateKeySpec(coordinate(jwk.get("d").asString()), curve));
            publicKey = factory.generatePublic(new ECPublicKeySpec(new ECPoint(
                    coordinate(jwk.get("x").asString()), coordinate(jwk.get("y").asString())), curve));
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            throw new IllegalStateException("AI 서명 키를 읽을 수 없습니다.");
        }
    }

    public String sign(AiRequestIdentity identity, String delegation) {
        try {
            long issued = clock.instant().getEpochSecond();
            Map<String, Object> claims = new LinkedHashMap<>();
            claims.put("iss", properties.issuer());
            claims.put("aud", "ai-gateway");
            claims.put("sys", properties.systemId());
            claims.put("iat", issued);
            claims.put("exp", Math.addExact(issued, 60));
            claims.put("sub", identity.subject());
            claims.put("scope", "READ");
            claims.put("perm", identity.permissionCodes().stream().sorted().toList());
            claims.put("pdg", AiDelegationCodec.digest(identity.permissionCodes()));
            if (delegation != null) claims.put("dlg", delegation);
            String input = encode(json.writeValueAsBytes(Map.of("alg", "ES256", "kid", kid))) + "."
                    + encode(json.writeValueAsBytes(claims));
            // JOSE는 DER 대신 고정 길이 R || S를 요구한다. JDK P1363 구현을 사용한다.
            Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
            signature.initSign(key);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + encode(signature.sign());
        } catch (GeneralSecurityException | RuntimeException failure) {
            throw new AiIdentityService.Failure(500, "SIGNING_FAILED", "sign");
        }
    }

    public String signJob(AiRequestIdentity identity) {
        try { return sign(identity, delegations.issue(identity.subject(), identity.permissionCodes())); }
        catch (RuntimeException failure) { throw new AiIdentityService.Failure(500, "SIGNING_FAILED", "sign"); }
    }

    public AiDelegationCodec.Verified verifyRead(String assertion, String subject, String pdg) {
        try {
            String[] parts = assertion.split("\\.", -1);
            if (parts.length != 3) throw denied();
            var header = json.readTree(decode(parts[0]));
            if (!header.isObject() || !Set.copyOf(header.propertyNames()).equals(Set.of("alg", "kid"))
                    || !header.get("alg").isString() || !header.get("kid").isString()
                    || !"ES256".equals(header.get("alg").asString()) || !kid.equals(header.get("kid").asString())) throw denied();
            byte[] rawSignature = decode(parts[2]);
            if (rawSignature.length != 64) throw denied();
            Signature signature = Signature.getInstance("SHA256withECDSAinP1363Format");
            signature.initVerify(publicKey);
            signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!signature.verify(rawSignature)) throw denied();
            var claims = json.readTree(decode(parts[1]));
            if (!claims.isObject() || claims.has("dlg")
                    || !matches(claims, "iss", properties.issuer()) || !matches(claims, "sys", properties.systemId())
                    || !matches(claims, "aud", "ai-gateway") || !matches(claims, "sub", subject)
                    || !matches(claims, "scope", "READ") || !matches(claims, "pdg", pdg)) throw denied();
            var issued = claims.get("iat");
            var expiry = claims.get("exp");
            if (issued == null || expiry == null || !issued.isIntegralNumber() || !expiry.isIntegralNumber()
                    || !issued.canConvertToLong() || !expiry.canConvertToLong()) throw denied();
            Instant now = clock.instant();
            Instant start = Instant.ofEpochSecond(issued.longValue());
            Instant end = Instant.ofEpochSecond(expiry.longValue());
            if (now.isBefore(start) || !now.isBefore(end) || !start.isBefore(end) || end.isAfter(start.plusSeconds(60))) throw denied();
            var codes = claims.get("perm");
            if (codes == null || !codes.isArray() || codes.size() > 256) throw denied();
            var permissions = new TreeSet<String>();
            for (var code : codes) {
                if (!code.isString() || !table.contains(code.asString())
                        || !permissions.add(code.asString())) throw denied();
            }
            if (!AiDelegationCodec.digest(permissions).equals(pdg)) throw denied();
            return new AiDelegationCodec.Verified(permissions, pdg, end);
        } catch (GeneralSecurityException | RuntimeException invalid) {
            throw denied();
        }
    }

    private static boolean matches(tools.jackson.databind.JsonNode claims, String claim, String expected) {
        var value = claims.get(claim);
        return value != null && value.isString() && expected.equals(value.asString());
    }

    private static BigInteger coordinate(String value) { return new BigInteger(1, decode(value)); }
    private static byte[] decode(String value) {
        byte[] decoded = Base64.getUrlDecoder().decode(value);
        if (!encode(decoded).equals(value)) throw denied();
        return decoded;
    }
    private static AiIdentityService.Failure denied() {
        return new AiIdentityService.Failure(403, "DELEGATION_DENIED", "delegate");
    }

    private static String encode(byte[] bytes) { return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
}
