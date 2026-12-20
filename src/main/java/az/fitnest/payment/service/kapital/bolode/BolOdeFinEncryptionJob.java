package az.fitnest.payment.service.kapital.bolode;

import az.fitnest.payment.security.pii.FinCodeConverter;
import az.fitnest.payment.security.pii.PiiCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

/**
 * Seals every FIN not yet encrypted with the active key (rows from before encryption, from an old pod
 * during a rollout, or after a key rotation) and fills its search hash. Runs at startup and every 5 minutes.
 * Each row commits on its own (the pool does not auto-commit) and only if unchanged since it was read,
 * so replicas never overwrite each other. Logs ids and counts only, never a FIN.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BolOdeFinEncryptionJob {

    private final JdbcTemplate jdbc;
    private final PiiCipher cipher;
    private final TransactionTemplate tx;

    @EventListener(ApplicationReadyEvent.class)
    public void atStartup() {
        reportUnknownKeys();
        sealPending();
    }

    @Scheduled(fixedDelayString = "PT5M", initialDelayString = "PT5M")
    public void periodically() {
        sealPending();
    }

    /** A row sealed with a key no longer configured cannot be read; say so loudly instead of failing pages later. */
    void reportUnknownKeys() {
        try {
            List<String> ids = jdbc.queryForList(
                    "SELECT DISTINCT split_part(fin_code, ':', 2) FROM bol_ode_applications WHERE fin_code LIKE 'enc:%'",
                    String.class);
            for (String id : ids) {
                if (!cipher.hasKey(id)) {
                    log.error("[BolOde] FIN key '{}' is used by stored rows but not configured; those rows cannot be read",
                            id.length() > 16 ? id.substring(0, 16) : id);
                }
            }
        } catch (RuntimeException e) {
            log.error("[BolOde] FIN key check failed: {}", e.getClass().getSimpleName());
        }
    }

    /** Returns how many rows were sealed. */
    public int sealPending() {
        int sealed = 0;
        try {
            var rows = jdbc.queryForList(
                    "SELECT id, fin_code FROM bol_ode_applications WHERE fin_hash IS NULL OR fin_code NOT LIKE ?",
                    cipher.activePrefix() + "%");
            for (var row : rows) {
                long id = ((Number) row.get("id")).longValue();
                String stored = (String) row.get("fin_code");
                try {
                    String fin = cipher.isEncrypted(stored) ? cipher.decrypt(stored, FinCodeConverter.PURPOSE) : stored;
                    Integer n = tx.execute(status -> jdbc.update(
                            "UPDATE bol_ode_applications SET fin_code = ?, fin_hash = ? WHERE id = ? AND fin_code = ?",
                            cipher.encrypt(fin, FinCodeConverter.PURPOSE),
                            BolOdeApplicationService.finSearchHash(cipher, fin),
                            id, stored));
                    sealed += n == null ? 0 : n;
                } catch (RuntimeException e) {
                    log.error("[BolOde] FIN encryption failed for application id={}: {}", id, e.getClass().getSimpleName());
                }
            }
            if (sealed > 0) {
                log.warn("[BolOde] Encrypted FIN on {} application(s)", sealed);
            }
        } catch (RuntimeException e) {
            log.error("[BolOde] FIN encryption job failed: {}", e.getClass().getSimpleName());
        }
        return sealed;
    }
}
