package br.com.scriptping.accesspoint;

import br.com.scriptping.client.radio.RadioClientAssessmentTask;
import br.com.scriptping.security.SecurityConfiguration;
import br.com.scriptping.users.UserRepository;
import br.com.scriptping.users.UserService;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(AccessPointRefreshController.class)
@Import(SecurityConfiguration.class)
@WithMockUser(roles = "ADMIN")
class AccessPointRefreshControllerTests {
    @Autowired MockMvc mvc;
    @MockitoBean RadioClientAssessmentTask assessment;
    @MockitoBean UserRepository users;
    @MockitoBean UserService userService;

    @Test void streamsProgressAndSuccessForOneAp() throws Exception {
        when(assessment.refresh(eq("42"), anyString(), any())).thenAnswer(call -> {
            RadioClientAssessmentTask.Progress progress = call.getArgument(2);
            progress.log().accept(new RadioClientAssessmentTask.Step(false, "Coletando amostra wireless 1 de 30.", "wireless-samples"));
            progress.beginCommit().run();
            return "Histórico gravado.";
        });
        var result = mvc.perform(post("/api/ap/42/refresh/logs").param("token", UUID.randomUUID().toString())
                .with(csrf())).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
            .andExpect(header().string("X-Accel-Buffering", "no"))
            .andExpect(content().string(containsString("Coletando amostra wireless 1 de 30.")))
            .andExpect(content().string(containsString("\"progressKey\":\"wireless-samples\"")))
            .andExpect(content().string(containsString("\"state\":\"success\"")))
            .andExpect(response -> org.junit.jupiter.api.Assertions.assertTrue(response.getResponse()
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8).contains("Histórico gravado.")));
        verify(assessment).refresh(eq("42"), anyString(), any());
    }

    @Test void streamsTheConnectionFailureInsteadOfGenericLogMessage() throws Exception {
        when(assessment.refresh(eq("42"), anyString(), any())).thenThrow(
            new IllegalStateException("internal details must not be sent", new java.net.ConnectException("Connection refused")));
        var result = mvc.perform(post("/api/ap/42/refresh/logs").param("token", UUID.randomUUID().toString())
                .with(csrf())).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
            .andExpect(content().string(containsString("\"state\":\"error\"")))
            .andExpect(content().string(containsString("connection refused")))
            .andExpect(content().string(org.hamcrest.Matchers.not(containsString("internal details must not be sent"))))
            .andExpect(content().string(org.hamcrest.Matchers.not(containsString("\"state\":\"success\""))));
    }

    @Test void preservesProviderConnectionReason() throws Exception {
        when(assessment.refresh(eq("42"), anyString(), any())).thenThrow(
            new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY,
                "API MikroTik na porta 8728: Tempo limite de comunicação excedido (timeout)."));
        var result = mvc.perform(post("/api/ap/42/refresh/logs").param("token", UUID.randomUUID().toString())
                .with(csrf())).andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
            .andExpect(content().string(containsString("\"state\":\"error\"")))
            .andExpect(content().string(containsString("API MikroTik na porta 8728")))
            .andExpect(content().string(containsString("(timeout)")));
    }

    @Test @WithMockUser(roles = "USER")
    void nonAdministratorCannotStartOrCancel() throws Exception {
        String token = UUID.randomUUID().toString();
        for (String path : new String[]{"/api/ap/42/refresh/logs", "/api/ap/42/refresh/logs/cancel"})
            mvc.perform(post(path).param("token", token).with(csrf())).andExpect(status().isForbidden());
        verifyNoInteractions(assessment);
    }
}
