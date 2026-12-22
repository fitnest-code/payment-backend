package az.fitnest.payment.event;

import az.fitnest.payment.dto.coin.WelcomeBonusRequest;
import az.fitnest.payment.dto.coin.CoinWalletResponse;
import az.fitnest.payment.repository.CoinTransactionRepository;
import az.fitnest.payment.repository.CoinWalletRepository;
import az.fitnest.payment.repository.PaymentRepository;
import az.fitnest.payment.repository.UserCardRepository;
import az.fitnest.payment.repository.WelcomeBonusIdentifierRepository;
import az.fitnest.payment.service.CoinWalletService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentEventListenerTest {

    @Mock
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @Mock
    private UserCardRepository userCardRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private CoinTransactionRepository coinTransactionRepository;

    @Mock
    private CoinWalletRepository coinWalletRepository;

    @Mock
    private WelcomeBonusIdentifierRepository welcomeBonusIdentifierRepository;

    @Mock
    private CoinWalletService coinWalletService;

    private PaymentEventListener paymentEventListener;

    @BeforeEach
    void setUp() {
        TransactionTemplate transactionTemplate = new TransactionTemplate() {
            @Override
            public void executeWithoutResult(Consumer<org.springframework.transaction.TransactionStatus> action)
                    throws TransactionException {
                action.accept(null);
            }

            @Override
            public <T> T execute(TransactionCallback<T> action) throws TransactionException {
                return action.doInTransaction(null);
            }
        };
        paymentEventListener = new PaymentEventListener(
                jdbcTemplate,
                userCardRepository,
                paymentRepository,
                coinTransactionRepository,
                coinWalletRepository,
                welcomeBonusIdentifierRepository,
                coinWalletService,
                new ObjectMapper(),
                transactionTemplate
        );
    }

    @Test
    @DisplayName("REGISTRATION_COMPLETED - Welcome Bonus avtomatik verilir, client müraciəti tələb olunmur")
    void testRegistrationCompleted_AwardsWelcomeBonus() {
        String event = """
                {
                  "eventType": "REGISTRATION_COMPLETED",
                  "userId": 100,
                  "phone": "+994501234567",
                  "email": "user@fitnest.az"
                }
                """;

        CoinWalletResponse mockResponse = CoinWalletResponse.builder()
                .totalBalance(new BigDecimal("50.00"))
                .build();
        when(coinWalletService.awardWelcomeBonus(eq(100L), any(WelcomeBonusRequest.class)))
                .thenReturn(mockResponse);

        paymentEventListener.consumeUserEvent(event);

        ArgumentCaptor<WelcomeBonusRequest> captor = ArgumentCaptor.forClass(WelcomeBonusRequest.class);
        verify(coinWalletService, times(1)).awardWelcomeBonus(eq(100L), captor.capture());
        assertEquals("+994501234567", captor.getValue().getPhone());
        assertEquals("user@fitnest.az", captor.getValue().getEmail());
    }

    @Test
    @DisplayName("REGISTRATION_COMPLETED - Bonus artıq verilibsə (idempotent) xəta atmır")
    void testRegistrationCompleted_DuplicateBonusIsIdempotent() {
        String event = """
                {
                  "eventType": "REGISTRATION_COMPLETED",
                  "userId": 100
                }
                """;

        when(coinWalletService.awardWelcomeBonus(eq(100L), any()))
                .thenThrow(new RuntimeException("Welcome bonus bu istifadəçiyə artıq verilib"));

        paymentEventListener.consumeUserEvent(event);

        verify(coinWalletService, times(1)).awardWelcomeBonus(eq(100L), any());
    }

    @Test
    @DisplayName("USER_HARD_DELETED - User kartları, ödənişlər və bütün coin izləri silinir")
    void testUserHardDeleted_DeletesUserData() {
        String event = """
                {
                  "eventType": "USER_HARD_DELETED",
                  "userId": 200
                }
                """;

        paymentEventListener.consumeUserEvent(event);

        // Linked rows (refunds, bank callbacks, Böl ödə) are found through the payments, so they must go first.
        InOrder order = inOrder(jdbcTemplate, paymentRepository);
        order.verify(jdbcTemplate).update(startsWith("DELETE FROM payment_refunds"), eq(200L));
        order.verify(jdbcTemplate).update(startsWith("DELETE FROM bol_ode_application_events"), eq(200L));
        order.verify(jdbcTemplate).update(startsWith("DELETE FROM bol_ode_applications"), eq(200L));
        order.verify(paymentRepository).deleteByUserId(200L);
        verify(userCardRepository, times(1)).deleteByUserId(200L);
        verify(paymentRepository, times(1)).deleteByUserId(200L);
        verify(coinTransactionRepository, times(1)).deleteByUserId(200L);
        verify(coinWalletRepository, times(1)).deleteByUserId(200L);
        verify(welcomeBonusIdentifierRepository, times(1)).deleteByUserId(200L);
        verifyNoInteractions(coinWalletService);
    }

    @Test
    @DisplayName("Bilinməyən event tipi - heç bir əməliyyat baş vermir")
    void testUnknownEventType_IsIgnored() {
        String event = """
                {
                  "eventType": "SOME_OTHER_EVENT",
                  "userId": 300
                }
                """;

        paymentEventListener.consumeUserEvent(event);

        verifyNoInteractions(coinWalletService);
        verifyNoInteractions(userCardRepository);
        verifyNoInteractions(paymentRepository);
    }
}
