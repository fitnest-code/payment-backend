package az.fitnest.payment.controller;

import az.fitnest.payment.config.SecurityConfig;
import az.fitnest.payment.security.FitnestSecurityFilter;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real security chain: card-provider refund/reversal URLs and the coin admin class need ADMIN. */
class RefundEndpointsAccessTest {

    @RestController
    static class Stub {
        @org.springframework.web.bind.annotation.GetMapping("/payment/abb/action/status/X")
        String status() {
            return "ok";
        }

        @PostMapping({"/payment/abb/action/complete", "/payment/bob/refund", "/payment/kapital/refund",
                "/payment/abb/action/reverse-online", "/payment/abb/action/reverse-offline"})
        String ok() {
            return "ok";
        }
    }

    @EnableWebMvc
    static class Config {
        @Bean
        Stub stub() {
            return new Stub();
        }
    }

    @Test
    void onlyAdminCanRefundOrReverse() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class, SecurityConfig.class, FitnestSecurityFilter.class);
            context.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", jakarta.servlet.Filter.class)).build();

            for (String path : new String[]{"/payment/bob/refund", "/payment/kapital/refund",
                    "/payment/abb/action/reverse-online", "/payment/abb/action/reverse-offline",
                    "/payment/abb/action/complete"}) {
                mvc.perform(post(path).header("X-User-Id", "7").header("X-Scopes", "USER"))
                        .andExpect(status().isUnauthorized());
                mvc.perform(post(path).header("X-User-Id", "1").header("X-Scopes", "ADMIN"))
                        .andExpect(status().isOk());
            }
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .get("/payment/abb/action/status/X").header("X-User-Id", "7").header("X-Scopes", "USER"))
                    .andExpect(status().isOk()); // apps poll it; the controller limits it to the owner
        }
    }

    @Test
    void abbActionMethodsCarryPreAuthorize() throws Exception {
        for (String m : new String[]{"completePayment", "onlineReversal", "offlineReversal"}) {
            org.junit.jupiter.api.Assertions.assertNotNull(AbbPaymentController.class
                    .getMethod(m, az.fitnest.payment.dto.abb.AbbTransactionActionRequest.class)
                    .getAnnotation(PreAuthorize.class), m);
        }
    }

    @Test
    void coinAdminControllerIsAdminOnly() {
        org.junit.jupiter.api.Assertions.assertEquals("hasRole('ADMIN')",
                CoinAdminController.class.getAnnotation(PreAuthorize.class).value());
    }
}
