package az.fitnest.payment.controller;

import az.fitnest.payment.client.SubscriptionPackageGrpcClient;
import az.fitnest.payment.client.abb.bnpl.AbbBnplProperties;
import az.fitnest.payment.config.SecurityConfig;
import az.fitnest.payment.dto.abb.bnpl.BnplStatusResponse;
import az.fitnest.payment.security.FitnestSecurityFilter;
import az.fitnest.payment.service.BnplIntegrationService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Runs the real security chain: only an admin may refund a BNPL order. */
class BnplRefundAccessTest {

    private static final BnplIntegrationService SERVICE = mock(BnplIntegrationService.class);

    @EnableWebMvc
    static class Config {
        @Bean
        BnplPaymentController controller() {
            AbbBnplProperties properties = new AbbBnplProperties();
            properties.setMaintenanceMode(false);
            return new BnplPaymentController(SERVICE, properties, mock(SubscriptionPackageGrpcClient.class));
        }
    }

    @Test
    void onlyAdminCanRefund() throws Exception {
        when(SERVICE.getLocalStatus("REF")).thenReturn(BnplStatusResponse.builder()
                .paymentStatus("REVERSED").reversedAmount(200d).reversableAmount(0d).build());
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class, SecurityConfig.class, FitnestSecurityFilter.class);
            context.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", jakarta.servlet.Filter.class)).build();

            for (String prefix : new String[]{"/payment/abb/bnpl/REF", "/api/v2/payment/abb/bnpl/REF"}) {
                mvc.perform(put(prefix + "/reverse").header("X-User-Id", "7").header("X-Scopes", "USER"))
                        .andExpect(status().isUnauthorized());
                mvc.perform(put(prefix + "/partial-reverse").header("X-User-Id", "7").header("X-Scopes", "USER")
                                .contentType("application/json").content("{\"amount\":10}"))
                        .andExpect(status().isUnauthorized());
            }
            verify(SERVICE, never()).fullReverse(org.mockito.ArgumentMatchers.eq("REF"), org.mockito.ArgumentMatchers.any());

            mvc.perform(put("/api/v2/payment/abb/bnpl/REF/reverse")
                            .header("X-User-Id", "1").header("X-Scopes", "ADMIN"))
                    .andExpect(status().isOk());
            verify(SERVICE).fullReverse("REF", 1L);
        }
    }
}
