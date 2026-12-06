package br.com.scriptping.client.radio;

import br.com.scriptping.accesspoint.AccessPointService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(RadioClientController.class)
@WithMockUser
class RadioClientPageTests {
    @Autowired MockMvc mvc;
    @MockitoBean RadioClientService clients;
    @MockitoBean AccessPointService aps;
    @Test void rendersSummaryAndHistoryInTheSameModal() throws Exception {
        String html = mvc.perform(get("/clientes/radio")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(html.indexOf("incident-radio-group-picker")).isLessThan(html.indexOf("incident-radio-ap-picker"));
        assertThat(html.indexOf("incident-radio-ap-picker")).isLessThan(html.indexOf("incident-radio-client-picker"));
        assertThat(html.indexOf("incident-radio-client-picker")).isLessThan(html.indexOf("incident-radio-status-picker"));
        assertThat(html).contains("Clientes Rádio", "hosts-table", "form-dialog", "Vincular login");
        assertThat(html).contains("Informações do cliente", "Histórico de coletas", "Sinal (RSSI)",
            "id=\"radio-summary-signal\"", "id=\"radio-summary-status\"", "id=\"radio-summary-latency\"", "id=\"radio-summary-loss\"");
        assertThat(html).contains("form-dialog-footer", "id=\"radio-cancel\"")
            .doesNotContain("id=\"radio-delete\"", "id=\"radio-select-all\"", "id=\"radio-client-delete\"");
        assertThat(html).doesNotContain("Copiar todos", "radio-copy-all", "Identificação e status", "Métricas por coleta", "id=\"radio-summary-ap\"", "id=\"radio-summary-date\"",
            "id=\"radio-summary-connection\"", "id=\"radio-summary-interface\"");
        assertThat(html).containsSubsequence("id=\"radio-dialog\"", "modal-header-divider",
            "Resumo da conexão", "id=\"radio-last-collection\"", "id=\"radio-history\"",
            "id=\"radio-history-items\"", "id=\"radio-history-pagination\"", "id=\"radio-cancel\"");
        assertThat(html).doesNotContain("id=\"radio-overview-tab\"", "id=\"radio-history-tab\"");
        assertThat(html.split("id=\"radio-dialog-title\"", -1)).hasSize(2);
        assertThat(html).containsSubsequence("id=\"radio-collection-dialog\"", "form-dialog-frame",
            "id=\"radio-collection-close-top\"", "modal-header-divider", "id=\"radio-collection-details\"",
            "form-dialog-footer", "id=\"radio-collection-cancel\"");
        assertThat(html).doesNotContain("id=\"radio-collection-delete\"");
    }
    @Test @WithMockUser(roles = "ADMIN")
    void administratorCanSelectAndDeleteClients() throws Exception {
        String html = mvc.perform(get("/clientes/radio")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(html).contains("id=\"radio-select-all\"", "id=\"radio-delete\"", "id=\"radio-pagination\"");
        assertThat(html).containsSubsequence("form-dialog-footer", "id=\"radio-client-delete\"", "id=\"radio-cancel\"");
        org.mockito.Mockito.when(clients.delete(java.util.List.of("client-1"))).thenReturn(1);
        mvc.perform(post("/api/clients/radio/excluir")
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf())
                .contentType("application/json").content("{\"ids\":[\"client-1\"]}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(1));
    }

    @Test void bindingStartsAtConfirmationEvenIfAnOlderClientSendsADate() throws Exception {
        long before = System.currentTimeMillis();
        mvc.perform(post("/api/clients/radio/client-1/binding")
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf())
                .contentType("application/json")
                .content("{\"login\":\"alice\",\"confirm\":true,\"from\":1}"))
            .andExpect(status().isOk());
        var start = org.mockito.ArgumentCaptor.forClass(Long.class);
        org.mockito.Mockito.verify(clients).manual(org.mockito.ArgumentMatchers.eq("client-1"),
            org.mockito.ArgumentMatchers.eq("alice"), start.capture(), org.mockito.ArgumentMatchers.eq("user"),
            org.mockito.ArgumentMatchers.eq(true));
        assertThat(start.getValue()).isBetween(before, System.currentTimeMillis());
    }

    @Test void browserVisitPersistenceEndpointHasBeenRemoved() throws Exception {
        mvc.perform(post("/api/ap/ap/radio-visits/visit/close")
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()))
            .andExpect(status().isNotFound());
        org.mockito.Mockito.verifyNoInteractions(clients);
    }
}
