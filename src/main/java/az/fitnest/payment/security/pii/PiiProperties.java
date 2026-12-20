package az.fitnest.payment.security.pii;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * Keys for personal data stored in the database (from Key Vault, never from the repo).
 *
 * @param activeKey id of the key new values are encrypted with
 * @param keys      key id → base64 of exactly 32 random bytes (AES-256); old ids stay to read old rows
 * @param indexKey  base64 of exactly 32 random bytes for the search hash; separate from the encryption keys
 */
@ConfigurationProperties(prefix = "bol-ode.pii")
public record PiiProperties(String activeKey, Map<String, String> keys, String indexKey) {
}
