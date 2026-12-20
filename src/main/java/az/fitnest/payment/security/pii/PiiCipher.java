package az.fitnest.payment.security.pii;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Encrypts personal data for storage: AES-256-GCM, a fresh random 96-bit nonce per value, a 128-bit tag.
 * Stored as {@code enc:<keyId>:<base64url(nonce || ciphertext || tag)>}. The key id and the field's purpose
 * are authenticated (AAD), so a value cannot be moved to another column or relabelled to another key.
 * Lookups use {@link #searchHash}, an HMAC-SHA256 under a separate key, never the ciphertext.
 * Fails at startup when a key is missing or not exactly 32 bytes. Messages never carry plaintext.
 */
@Component
@EnableConfigurationProperties(PiiProperties.class)
public class PiiCipher {

    public static final String PREFIX = "enc:";
    private static final String ALGORITHM = "AES/GCM/NoPadding";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BYTES = 32;
    private static final Pattern KEY_ID = Pattern.compile("[a-z0-9]{1,16}");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String activeKeyId;
    private final Map<String, SecretKey> keys;
    private final SecretKey indexKey;

    public PiiCipher(PiiProperties properties) {
        if (properties.keys() == null || properties.keys().isEmpty()) {
            throw new IllegalStateException("bol-ode.pii.keys is not configured");
        }
        this.keys = properties.keys().entrySet().stream().collect(Collectors.toUnmodifiableMap(
                e -> requireKeyId(e.getKey()),
                e -> new SecretKeySpec(decodeKey("bol-ode.pii.keys." + e.getKey(), e.getValue()), "AES")));
        this.activeKeyId = properties.activeKey();
        if (activeKeyId == null || !keys.containsKey(activeKeyId)) {
            throw new IllegalStateException("bol-ode.pii.active-key must name one of bol-ode.pii.keys");
        }
        byte[] index = decodeKey("bol-ode.pii.index-key", properties.indexKey());
        for (SecretKey key : keys.values()) {
            if (MessageDigest.isEqual(key.getEncoded(), index)) {
                throw new IllegalStateException("bol-ode.pii.index-key must differ from the encryption keys");
            }
        }
        this.indexKey = new SecretKeySpec(index, "HmacSHA256");
    }

    /** Encrypts {@code plaintext} for the field named by {@code purpose} (e.g. "bol_ode_applications.fin_code"). */
    public String encrypt(String plaintext, String purpose) {
        if (plaintext == null) {
            return null;
        }
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.ENCRYPT_MODE, keys.get(activeKeyId), new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(aad(activeKeyId, purpose));
            byte[] sealed = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[NONCE_BYTES + sealed.length];
            System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
            System.arraycopy(sealed, 0, out, NONCE_BYTES, sealed.length);
            return PREFIX + activeKeyId + ":" + Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PII encryption failed", e);
        }
    }

    /** Decrypts a value written by {@link #encrypt}; anything else is refused. */
    public String decrypt(String stored, String purpose) {
        if (stored == null) {
            return null;
        }
        String[] parts = stored.split(":", 3);
        if (parts.length != 3 || !stored.startsWith(PREFIX)) {
            throw new IllegalStateException("PII value is not encrypted");
        }
        SecretKey key = keys.get(parts[1]);
        if (key == null) {
            throw new IllegalStateException("PII key '" + (parts[1].length() > 16 ? parts[1].substring(0, 16) : parts[1]) + "' is not configured");
        }
        try {
            byte[] in = Base64.getUrlDecoder().decode(parts[2]);
            if (in.length < NONCE_BYTES + TAG_BITS / 8) {
                throw new IllegalStateException("PII value is truncated");
            }
            Cipher cipher = Cipher.getInstance(ALGORITHM);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, in, 0, NONCE_BYTES));
            cipher.updateAAD(aad(parts[1], purpose));
            return new String(cipher.doFinal(in, NONCE_BYTES, in.length - NONCE_BYTES), StandardCharsets.UTF_8);
        } catch (AEADBadTagException e) {
            throw new IllegalStateException("PII value failed authentication (tampered, wrong key or wrong field)");
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("PII decryption failed", e);
        }
    }

    public boolean isEncrypted(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    public boolean hasKey(String keyId) {
        return keys.containsKey(keyId);
    }

    /** What every value sealed with the active key starts with; anything else gets re-sealed. */
    public String activePrefix() {
        return PREFIX + activeKeyId + ":";
    }

    /** Deterministic keyed hash for exact-match lookup; lower-case hex, 64 characters. */
    public String searchHash(String normalized, String purpose) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(indexKey);
            mac.update(purpose.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) 0);
            return HexFormat.of().formatHex(mac.doFinal(normalized.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PII search hash failed", e);
        }
    }

    private static byte[] aad(String keyId, String purpose) {
        return ("fitnest-pii/v1/" + purpose + "/" + keyId).getBytes(StandardCharsets.UTF_8);
    }

    private static String requireKeyId(String id) {
        if (id == null || !KEY_ID.matcher(id).matches()) {
            throw new IllegalStateException("bol-ode.pii.keys ids must be 1-16 lower-case letters or digits");
        }
        return id;
    }

    private static byte[] decodeKey(String name, String base64) {
        if (base64 == null || base64.isBlank()) {
            throw new IllegalStateException(name + " is not configured");
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(name + " is not valid base64");
        }
        if (key.length != KEY_BYTES) {
            throw new IllegalStateException(name + " must be exactly 32 random bytes (base64)");
        }
        return key;
    }
}
