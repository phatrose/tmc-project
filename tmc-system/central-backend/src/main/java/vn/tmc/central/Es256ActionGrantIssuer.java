package vn.tmc.central;

import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import vn.tmc.central.usermgmt.api.Role;
import vn.tmc.central.usermgmt.api.TokenIssuerPort;

/**
 * Ký Action Grant JWS ES256 (hạn 60 giây, aud=tmc-edge-action) cho re-auth override.
 */
public final class Es256ActionGrantIssuer implements TokenIssuerPort {

    private static final long GRANT_TTL_SECONDS = 60L;
    private static final Base64.Encoder B64_URL = Base64.getUrlEncoder().withoutPadding();

    private final KeyPair keyPair;
    private final String keyId;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    public Es256ActionGrantIssuer(String keyId, Clock clock, ObjectMapper objectMapper) {
        this(keyId, clock, objectMapper, generateEcP256KeyPair());
    }

    /**
     * Mục 8: khóa Action Grant bền vững trên volume (không ephemeral mỗi lần
     * recreate container). File JSON chứa PKCS8/X509 Base64, quyền 0600, thư
     * mục 0700; nạp lại đúng khóa cũ khi restart. Grant chỉ sống 60 giây nên
     * mất khóa không phá dữ liệu, nhưng khóa bền giúp edge verify ổn định qua
     * restart và audit kid nhất quán.
     */
    public Es256ActionGrantIssuer(String keyId, Clock clock, ObjectMapper objectMapper,
                                  java.nio.file.Path keystorePath) {
        this(keyId, clock, objectMapper, loadOrCreate(keystorePath));
    }

    private Es256ActionGrantIssuer(String keyId, Clock clock, ObjectMapper objectMapper, KeyPair keyPair) {
        this.keyId = Objects.requireNonNull(keyId, "keyId required");
        this.clock = Objects.requireNonNull(clock, "clock required");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper required");
        this.keyPair = Objects.requireNonNull(keyPair, "keyPair required");
    }

    private static KeyPair loadOrCreate(java.nio.file.Path path) {
        Objects.requireNonNull(path, "keystorePath required");
        try {
            if (java.nio.file.Files.exists(path)) {
                vn.tmc.contracts.KeystoreFile.tighten(path);
                var node = new ObjectMapper().readTree(path.toFile());
                var kf = java.security.KeyFactory.getInstance("EC");
                var priv = kf.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(
                        Base64.getDecoder().decode(node.get("privateKeyPkcs8Base64").asText())));
                var pub = kf.generatePublic(new java.security.spec.X509EncodedKeySpec(
                        Base64.getDecoder().decode(node.get("publicKeyX509Base64").asText())));
                return new KeyPair(pub, priv);
            }
            KeyPair pair = generateEcP256KeyPair();
            var mapper = new ObjectMapper();
            var node = mapper.createObjectNode();
            node.put("publicKeyX509Base64", Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
            node.put("privateKeyPkcs8Base64", Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
            vn.tmc.contracts.KeystoreFile.writeAtomically(path, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(node));
            return pair;
        } catch (Exception e) {
            throw new IllegalStateException("Không thể nạp/tạo khóa Action Grant bền vững.", e);
        }
    }

    public PublicKey publicKey() {
        return keyPair.getPublic();
    }

    public String keyId() {
        return keyId;
    }

    @Override
    public String issueActionGrant(ActionGrantClaims claims) {
        Objects.requireNonNull(claims, "claims required");
        Objects.requireNonNull(claims.sub(), "sub required");
        Objects.requireNonNull(claims.action(), "action required");
        Objects.requireNonNull(claims.edgeId(), "edgeId required");
        Objects.requireNonNull(claims.gateId(), "gateId required");
        Objects.requireNonNull(claims.reason(), "reason required");

        Instant now = clock.instant();
        long iat = now.getEpochSecond();
        long exp = iat + GRANT_TTL_SECONDS;

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "ES256");
        header.put("kid", keyId);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", claims.sub());
        payload.put("iss", "tmc-central");
        payload.put("aud", "tmc-edge-action");
        payload.put("iat", iat);
        payload.put("nbf", iat);
        payload.put("exp", exp);
        payload.put("jti", UUID.randomUUID().toString());
        payload.put("action", claims.action());
        payload.put("edgeId", claims.edgeId());
        payload.put("gateId", claims.gateId());
        payload.put("employeeId", claims.employeeId());
        payload.put("reason", claims.reason());
        if (claims.role() != null) {
            payload.put("role", claims.role().name());
        }
        if (claims.scopes() != null) {
            payload.put("scopes", List.copyOf(claims.scopes()));
        }

        return signJws(header, payload);
    }

    @Override
    public String issueToken(String userId, Role role, List<String> scopes) {
        Objects.requireNonNull(userId, "userId required");
        Objects.requireNonNull(role, "role required");
        List<String> safeScopes = scopes == null ? List.of() : List.copyOf(scopes);

        Instant now = clock.instant();
        long iat = now.getEpochSecond();
        long exp = iat + GRANT_TTL_SECONDS;

        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "ES256");
        header.put("kid", keyId);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", userId);
        payload.put("iss", "tmc-central");
        payload.put("aud", "tmc-edge-action");
        payload.put("iat", iat);
        payload.put("nbf", iat);
        payload.put("exp", exp);
        payload.put("jti", UUID.randomUUID().toString());
        payload.put("role", role.name());
        payload.put("scopes", safeScopes);

        return signJws(header, payload);
    }

    private String signJws(Map<String, Object> header, Map<String, Object> payload) {
        try {
            String encodedHeader = B64_URL.encodeToString(objectMapper.writeValueAsBytes(header));
            String encodedPayload = B64_URL.encodeToString(objectMapper.writeValueAsBytes(payload));
            String signingInput = encodedHeader + "." + encodedPayload;

            Signature signer = Signature.getInstance("SHA256withECDSAinP1363Format");
            signer.initSign(keyPair.getPrivate());
            signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            String encodedSig = B64_URL.encodeToString(signer.sign());

            return signingInput + "." + encodedSig;
        } catch (Exception e) {
            throw new IllegalStateException("Không thể ký Action Grant ES256.", e);
        }
    }

    private static KeyPair generateEcP256KeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(new ECGenParameterSpec("secp256r1"));
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException("Không thể khởi tạo khóa EC P-256 cho Action Grant.", e);
        }
    }
}
