package az.fitnest.payment.security.pii;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Böl ödə FIN at rest: encrypted on write, decrypted on read. A row written before encryption
 * (plain FIN) reads as is until {@code BolOdeFinEncryptionJob} seals it.
 */
@Slf4j
@Component
@Converter
public class FinCodeConverter implements AttributeConverter<String, String> {

    public static final String PURPOSE = "bol_ode_applications.fin_code";

    private final PiiCipher cipher;

    public FinCodeConverter(PiiCipher cipher) {
        this.cipher = cipher;
    }

    @Override
    public String convertToDatabaseColumn(String fin) {
        return cipher.encrypt(fin, PURPOSE);
    }

    @Override
    public String convertToEntityAttribute(String stored) {
        if (stored == null || cipher.isEncrypted(stored)) {
            return cipher.decrypt(stored, PURPOSE);
        }
        // Not sealed yet (written before encryption or by an old pod); the job seals it within minutes.
        log.warn("[BolOde] Read an unencrypted FIN; it will be encrypted by the next job run");
        return stored;
    }
}
