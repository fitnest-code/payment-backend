package az.fitnest.payment.controller;

import az.fitnest.payment.config.SecurityConfig;
import az.fitnest.payment.dto.abb.bnpl.AbbBnplAdminCounts;
import az.fitnest.payment.security.FitnestSecurityFilter;
import az.fitnest.payment.service.AbbBnplAdminService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Real security chain: only an admin reaches the ABB Böl ödə back-office. */
class AbbBnplAdminAccessTest {

    private static final AbbBnplAdminService SERVICE = mock(AbbBnplAdminService.class);

    @EnableWebMvc
    static class Config {
        @Bean
        AbbBnplAdminController controller() {
            return new AbbBnplAdminController(SERVICE);
        }
    }

    @Test
    void onlyAdminCanUseTheBackOffice() throws Exception {
        when(SERVICE.counts()).thenReturn(new AbbBnplAdminCounts(0, Map.of()));
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Config.class, SecurityConfig.class, FitnestSecurityFilter.class);
            context.refresh();
            MockMvc mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", jakarta.servlet.Filter.class)).build();

            // The service maps access-denied to 401 (see SecurityConfig), never 200.
            for (String path : new String[]{"/api/v1/admin/abb-bnpl", "/api/v1/admin/abb-bnpl/counts",
                    "/api/v1/admin/abb-bnpl/REF"}) {
                mvc.perform(get(path).header("X-User-Id", "7").header("X-Scopes", "USER"))
                        .andExpect(status().isUnauthorized());
            }
            mvc.perform(post("/api/v1/admin/abb-bnpl/REF/refresh").header("X-User-Id", "7").header("X-Scopes", "USER"))
                    .andExpect(status().isUnauthorized());
            verify(SERVICE, never()).refresh(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

            mvc.perform(get("/api/v1/admin/abb-bnpl/counts").header("X-User-Id", "1").header("X-Scopes", "ADMIN"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            mvc.perform(post("/api/v1/admin/abb-bnpl/REF/refresh").header("X-User-Id", "1").header("X-Scopes", "ADMIN"));
            verify(SERVICE).refresh("REF", 1L);
        }
    }
}
