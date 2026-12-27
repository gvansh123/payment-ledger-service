package com.portfolio.ledger.account;

import com.portfolio.ledger.auth.JwtAuthenticationFilter;
import com.portfolio.ledger.auth.JwtService;
import com.portfolio.ledger.auth.UserPrincipal;
import com.portfolio.ledger.config.SecurityConfig;
import com.portfolio.ledger.user.UserRepository;
import com.portfolio.ledger.user.UserRole;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(OpeningBalanceController.class)
@Import({SecurityConfig.class, JwtAuthenticationFilter.class})
class OpeningBalanceControllerTest {
    @Autowired MockMvc mvc;
    @MockitoBean OpeningBalanceService service;
    @MockitoBean JwtService jwtService;
    @MockitoBean UserRepository userRepository;

    @Test
    void adminCanOpenAndReceivesStoredResponseShape() throws Exception {
        UUID accountId = UUID.randomUUID();
        UUID journalId = UUID.randomUUID();
        var principal = new UserPrincipal(UUID.randomUUID(), "admin@example.test", "hash", UserRole.ADMIN);
        var response = new OpeningBalanceService.OpeningBalanceResponse(
                accountId, journalId, new BigDecimal("12.5000"), "JPY", new BigDecimal("12.5000"));
        when(service.open(eq(principal), eq(accountId), eq("key"), any()))
                .thenReturn(new OpeningBalanceService.OpeningBalanceResult(201, response));

        mvc.perform(post("/api/v1/admin/accounts/{id}/opening-balance", accountId)
                        .with(authentication(new UsernamePasswordAuthenticationToken(
                                principal, null, principal.getAuthorities())))
                        .header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":12.5}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.accountId").value(accountId.toString()))
                .andExpect(jsonPath("$.journalTransactionId").value(journalId.toString()))
                .andExpect(jsonPath("$.currency").value("JPY"))
                .andExpect(jsonPath("$.balance").value(12.5));
    }

    @Test
    @WithMockUser(roles = "CUSTOMER")
    void customerIsForbidden() throws Exception {
        mvc.perform(post("/api/v1/admin/accounts/{id}/opening-balance", UUID.randomUUID())
                        .header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1}"))
                .andExpect(status().isForbidden());
        verify(service, never()).open(any(), any(), any(), any());
    }

    @Test
    void anonymousIsUnauthorized() throws Exception {
        mvc.perform(post("/api/v1/admin/accounts/{id}/opening-balance", UUID.randomUUID())
                        .header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void rejectsInvalidInputBeforeInvokingService() throws Exception {
        String path = "/api/v1/admin/accounts/" + UUID.randomUUID() + "/opening-balance";
        for (String amount : new String[] {"0", "-1", "0.00001", "1000000000000000"}) {
            mvc.perform(post(path).header("Idempotency-Key", "key")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":" + amount + "}"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path).header("Idempotency-Key", " ")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/admin/accounts/not-a-uuid/opening-balance")
                        .header("Idempotency-Key", "key")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"amount\":1}"))
                .andExpect(status().isBadRequest());
        verify(service, never()).open(any(), any(), any(), any());
    }
}
