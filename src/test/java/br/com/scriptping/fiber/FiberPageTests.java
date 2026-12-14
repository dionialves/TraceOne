package br.com.scriptping.fiber;

import br.com.scriptping.hosts.ManagedHost;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(FiberController.class)
@WithMockUser(roles = "ADMIN")
class FiberPageTests {
    @Autowired MockMvc mvc;
    @MockitoBean FiberInventory inventory;
    @MockitoBean OltMonitoring monitoring;

    @Test void rendersImportPanelAndFilteredClients() throws Exception {
        var group = new ManagedHost.Choice("9", "POP");
        var olt = new FiberInventory.Olt("42", "OLT principal", "192.0.2.42", 1L, "Leitura",
            List.of(group), "Datacom", "DM4612", 4, 3, 1, 8, 2);
        var other = new FiberInventory.Olt("44", "OLT secundária", "192.0.2.44", 1L, "Leitura",
            List.of(group), "Datacom", "DM4615", 1, 1, 0, 4, 1);
        when(inventory.olts()).thenReturn(List.of(olt, other));
        when(inventory.olt("42")).thenReturn(new FiberInventory.OltDetail("42", olt.name(), olt.ip(), 1L, "Leitura",
            olt.ponCount(), olt.manufacturer(), olt.model()));
        when(inventory.candidates(List.of(olt, other)))
            .thenReturn(List.of(new FiberInventory.HostOption("43", "OLT <nova>", "192.0.2.43")));
        when(inventory.clients()).thenReturn(List.of(
            new FiberInventory.Onu("42", "1.7", null, new BigDecimal("-23.12"),
                "João", "1/1/1", "300", true, "UP", "DACMED8CF2E5", null, 0L, 1L, null, "108, 109"),
            new FiberInventory.Onu("42", "1.8", null, null, "Maria", "1/1/1", null, false, null, null, null, null, 2L)));

        mvc.perform(get("/olt")).andExpect(status().isOk())
            .andExpect(content().string(containsString("Add OLT")))
            .andExpect(content().string(containsString("id=\"olt-dialog\"")))
            .andExpect(content().string(containsString("OLT &lt;nova&gt;")));
        mvc.perform(get("/olt").param("groupId", "9").param("hostId", "42", "44").param("onuStatus", "offline"))
            .andExpect(status().isOk())
            .andExpect(content().string(not(containsString("name=\"onuStatus\""))))
            .andExpect(content().string(containsString(">Datacom / DM4612</td>")))
            .andExpect(content().string(containsString(">Datacom / DM4615</td>")));
        var counts = new FiberInventory.OnuCounts(2, 1, 0);
        when(inventory.oltOnus("42")).thenReturn(new FiberInventory.OltOnus(counts,
            List.of(new FiberInventory.PonCounts("1/1/1", counts)), new FiberInventory.SignalCounts(0, 1, 0, 0)));
        mvc.perform(get("/olt/42")).andExpect(status().isOk())
            .andExpect(content().string(containsString("<p class=\"eyebrow\">OLT</p>")))
            .andExpect(content().string(containsString(">192.0.2.42</strong>")))
            .andExpect(content().string(containsString(">DM4612</h2>")))
            .andExpect(content().string(containsString("Datacom · OLT")))
            .andExpect(content().string(containsString("id=\"olt-actions\"")))
            .andExpect(content().string(not(containsString("Nome do equipamento"))))
            .andExpect(content().string(not(containsString("sysDescr"))))
            .andExpect(content().string(containsString("/api/hosts/42/availability?minutes=1440")))
            .andExpect(content().string(matchesPattern("(?s).*olt-summary.*Disponibilidade Operacional"
                + ".*Disponibilidade Técnica.*Perda de Pacotes.*Média de Latência"
                + ".*olt-host-history.*Disponibilidade Técnica e Operacional"
                + ".*Latência e Perda de Pacotes.*data-chart=\"cpu\".*olt-network-charts"
                + ".*Tráfego por interface.*Distribuição de ONUs por PON.*Potência RX das ONUs.*Capacidade de ONUs.*")))
            .andExpect(content().string(containsString("data-chart=\"cpu\"")))
            .andExpect(content().string(containsString("data-metric-total")))
            .andExpect(content().string(containsString("data-metric-free")))
            .andExpect(content().string(not(containsString("CPU nas últimas 60 min"))))
            .andExpect(content().string(containsString("Distribuição de ONUs por PON")))
            .andExpect(content().string(not(containsString("Capacidade total:"))))
            .andExpect(content().string(containsString("1022 (99,80%)")))
            .andExpect(content().string(containsString("Última coleta de ONUs: Leitura")))
            .andExpect(content().string(not(containsString("10 ONUs com pior sinal RX"))))
            .andExpect(content().string(not(containsString("/clientes/fibra?oltId=42"))))
            .andExpect(content().string(containsString("id=\"olt-refresh-dialog\"")))
            .andExpect(content().string(containsString("data-scan-url=\"/olt/42/escanear/logs\"")))
            .andExpect(content().string(containsString("/olt/42/excluir")));
        when(inventory.hasLinkedOnus("42")).thenReturn(true);
        mvc.perform(get("/olt/42")).andExpect(status().isOk())
            .andExpect(content().string(containsString("data-delete-blocked-message=\"" + FiberInventory.DELETE_BLOCKED_MESSAGE + "\"")));
        verify(inventory, never()).scan("42");
        mvc.perform(get("/clientes/fibra").param("oltId", "42").param("search", "dacmed8cf2e5"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">DACMED8CF2E5</a>")))
            .andExpect(content().string(containsString(">1/1/1</td>")))
            .andExpect(content().string(containsString(">Gemport</th>")))
            .andExpect(content().string(containsString(">Porta de serviço</th>")))
            .andExpect(content().string(containsString(">108, 109</td>")))
            .andExpect(content().string(containsString(">UP</td>")))
            .andExpect(content().string(not(containsString(">Última leitura</th>"))))
            .andExpect(content().string(not(containsString(">Serial GPON</th>"))))
            .andExpect(content().string(not(containsString("Maria"))));
    }

    @Test void filtersConnectionQualityUsingTheSameThresholdsAsRxTextColors() throws Exception {
        var olt = new FiberInventory.Olt("42", "OLT principal", null, null, "", List.of(),
            "Datacom", null, 5, 5, 0, 1, 1);
        var normal = onuWithSignal("normal", "-24.99");
        var attentionStart = onuWithSignal("attention-start", "-25");
        var attentionEnd = onuWithSignal("attention-end", "-27.99");
        var critical = onuWithSignal("critical", "-28");
        var unknown = onuWithSignal("unknown", null);
        when(inventory.olts()).thenReturn(List.of(olt));
        when(inventory.clients()).thenReturn(List.of(normal, attentionStart, attentionEnd, critical, unknown));

        mvc.perform(get("/clientes/fibra").param("connection", "NORMAL"))
            .andExpect(model().attribute("clients", List.of(normal)))
            .andExpect(content().string(containsString("style=\"color:var(--success)\"")));
        mvc.perform(get("/clientes/fibra").param("connection", "ATTENTION"))
            .andExpect(model().attribute("clients", List.of(attentionEnd, attentionStart)))
            .andExpect(content().string(containsString("style=\"color:var(--warning)\"")));
        mvc.perform(get("/clientes/fibra").param("connection", "CRITICAL"))
            .andExpect(model().attribute("clients", List.of(critical)))
            .andExpect(content().string(containsString("style=\"color:var(--error)\"")));
        mvc.perform(get("/clientes/fibra").param("connection", "UNKNOWN"))
            .andExpect(model().attribute("clients", List.of(unknown)));
        mvc.perform(get("/clientes/fibra").param("connection", "NORMAL", "UNKNOWN"))
            .andExpect(model().attribute("clients", List.of(normal, unknown)))
            .andExpect(content().string(containsString("Pesquisar condição")));
    }

    private static FiberInventory.Onu onuWithSignal(String index, String signal) {
        return new FiberInventory.Onu("42", index, null, signal == null ? null : new BigDecimal(signal),
            null, "1/1/1", null, true, "UP", null, null, null, 1L);
    }

    @Test void linksErpLoginToTheClientDialogAndServesItsHistory() throws Exception {
        var olt = new FiberInventory.Olt("42", "OLT principal", null, null, "", List.of(),
            "Datacom", null, 1, 1, 0, 1, 1);
        var onu = new FiberInventory.Onu("42", "1/1/1:7", "aa:bb:cc:dd:ee:ff", null,
            "Cliente", "1/1/1", "300", true, "UP", null, "fibra-7", 0L, 1L);
        var unlinked = new FiberInventory.Onu("42", "1/1/1:8", "aa:bb:cc:dd:ee:00", null,
            null, "1/1/1", null, true, "DOWN", null, null, null, 2L);
        when(inventory.olts()).thenReturn(List.of(olt));
        when(inventory.clients()).thenReturn(List.of(onu, unlinked));
        when(inventory.erpConfigured()).thenReturn(true);
        var collection = new FiberInventory.OnuCollection(onu.lastReadLabel(), onu.pon(), onu.description(),
            onu.vlan(), onu.signal(), onu.operationalState());
        when(inventory.clientDetails(onu.id(), 1)).thenReturn(
            new FiberInventory.ClientDetails(onu, olt.name(), onu.lastReadLabel(), List.of(collection), 1, 1));

        mvc.perform(get("/clientes/fibra")).andExpect(status().isOk())
            .andExpect(content().string(containsString("aria-controls=\"fiber-client-dialog\"")))
            .andExpect(content().string(containsString(">fibra-7</a>")))
            .andExpect(content().string(containsString(">Add Login</span>")))
            .andExpect(content().string(containsString("id=\"fiber-login-events\"")))
            .andExpect(content().string(containsString(">PON / Número</th>")))
            .andExpect(content().string(containsString(">1/1/1 - 7</td>")))
            .andExpect(content().string(containsString("Histórico de escaneamentos")))
            .andExpect(content().string(containsString("form=\"fiber-client-delete-form\"")))
            .andExpect(content().string(containsString("id=\"fiber-history-rows\"")));
        mvc.perform(get("/clientes/fibra").param("client", "fibra-7", unlinked.mac())
                .param("onuStatus", "online"))
            .andExpect(status().isOk())
            .andExpect(model().attribute("clients", List.of(onu)))
            .andExpect(content().string(containsString("aria-label=\"ONUs online\" aria-pressed=\"true\"")))
            .andExpect(content().string(containsString("aria-label=\"ONUs offline\" aria-pressed=\"false\"")))
            .andExpect(content().string(containsString("Pesquisar login ou MAC")))
            .andExpect(content().string(containsString("id=\"fiber-operation-meter\"")))
            .andExpect(content().string(containsString("id=\"fiber-client-description\"")))
            .andExpect(content().string(containsString("id=\"fiber-batch-description\"")))
            .andExpect(content().string(not(containsString("id=\"fiber-batch-unregister\""))));
        mvc.perform(get("/clientes/fibra").param("client", unlinked.mac()))
            .andExpect(status().isOk())
            .andExpect(model().attribute("clients", List.of(unlinked)));
        mvc.perform(get("/api/clients/fiber/details").param("id", onu.id().toString()))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.onu.erpLogin").value("fibra-7"))
            .andExpect(jsonPath("$.ponPositionLabel").value("1/1/1 - 7"))
            .andExpect(jsonPath("$.history[0].operationalState").value("UP"))
            .andExpect(jsonPath("$.total").value(1));
    }

    @Test void filtersOperationalStatesLoginLinksAndIncorrectDescriptionsOnTheClientsPage() throws Exception {
        var olt = new FiberInventory.Olt("42", "OLT principal", null, null, "", List.of(),
            "Datacom", null, 2, 1, 0, 1, 1);
        var incorrect = new FiberInventory.Onu("42", "1:1", "aa:bb:cc:dd:ee:01", new BigDecimal("-28"),
            "descrição", "1", null, true, "UP", null, "fibra-1", 0L, 1L);
        var missing = new FiberInventory.Onu("42", "1:2", "aa:bb:cc:dd:ee:02", null,
            null, "1", null, false, "UP", null, null, 0L, 2L);
        var correct = new FiberInventory.Onu("42", "1:3", "aa:bb:cc:dd:ee:03", new BigDecimal("-25"),
            "fibra-3", "1", null, true, null, null, "fibra-3", 0L, 3L);
        when(inventory.olts()).thenReturn(List.of(olt));
        when(inventory.clients()).thenReturn(List.of(incorrect, missing, correct));

        mvc.perform(get("/clientes/fibra").param("loginStatus", "unlinked").param("descriptionStatus", "incorrect"))
            .andExpect(status().isOk())
            .andExpect(model().attribute("clients", List.of(incorrect, missing, correct)))
            .andExpect(content().string(not(containsString("Sem vínculo de login"))))
            .andExpect(content().string(not(containsString("/clientes/fibra/inconsistencias"))));
        when(inventory.erpConfigured()).thenReturn(true);
        mvc.perform(get("/clientes/fibra").param("loginStatus", "unlinked"))
            .andExpect(model().attribute("clients", List.of(missing)))
            .andExpect(content().string(containsString("aria-label=\"Sem vínculo de login\" aria-pressed=\"true\"")));
        mvc.perform(get("/clientes/fibra").param("loginStatus", "linked"))
            .andExpect(model().attribute("clients", List.of(incorrect, correct)));
        mvc.perform(get("/clientes/fibra").param("onuStatus", "online"))
            .andExpect(model().attribute("clients", List.of(incorrect)))
            .andExpect(content().string(not(containsString("ONUs com estado desconhecido"))));
        mvc.perform(get("/clientes/fibra").param("descriptionStatus", "incorrect").param("connection", "CRITICAL"))
            .andExpect(model().attribute("clients", List.of(incorrect)))
            .andExpect(content().string(containsString("aria-label=\"Descrição diferente do login\" aria-pressed=\"true\"")));
    }

    @Test @WithMockUser
    void streamsTheResultOfARequestedLoginLink() throws Exception {
        var started = mvc.perform(post("/api/clients/fiber/7/login").with(csrf()).param("login", "fibra-7"))
            .andExpect(request().asyncStarted())
            .andReturn();
        mvc.perform(asyncDispatch(started))
            .andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith("application/x-ndjson"))
            .andExpect(content().string(containsString("\"state\":\"success\"")));
        verify(inventory).linkLogin(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq("fibra-7"),
            org.mockito.ArgumentMatchers.any());
    }

    @Test @WithMockUser
    void cancelsLoginLinkBeforeSaving() throws Exception {
        var validating = new java.util.concurrent.CountDownLatch(1);
        var finishValidation = new java.util.concurrent.CountDownLatch(1);
        var saved = new java.util.concurrent.atomic.AtomicBoolean();
        var token = java.util.UUID.randomUUID().toString();
        org.mockito.Mockito.doAnswer(call -> {
            var report = call.<java.util.function.Consumer<String>>getArgument(2);
            report.accept("Consultando o login no IXC.");
            validating.countDown();
            if (!finishValidation.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("A validação do teste não foi liberada.");
            }
            report.accept("Salvando o vínculo.");
            saved.set(true);
            return null;
        }).when(inventory).linkLogin(org.mockito.ArgumentMatchers.eq(7L),
            org.mockito.ArgumentMatchers.eq("fibra-7"), org.mockito.ArgumentMatchers.any());

        var started = mvc.perform(post("/api/clients/fiber/7/login").with(csrf())
            .param("login", "fibra-7").param("token", token)).andExpect(request().asyncStarted()).andReturn();
        try {
            org.assertj.core.api.Assertions.assertThat(validating.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            mvc.perform(post("/api/clients/fiber/7/login/cancel").with(csrf()).param("token", token))
                .andExpect(status().isNoContent());
        } finally {
            finishValidation.countDown();
        }
        mvc.perform(asyncDispatch(started)).andExpect(status().isOk())
            .andExpect(result -> org.assertj.core.api.Assertions.assertThat(
                result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("Vínculo cancelado."));
        org.assertj.core.api.Assertions.assertThat(saved.get()).isFalse();
    }

    @Test void streamsProvisioningResult() throws Exception {
        var started = mvc.perform(post("/api/clients/fiber/7/provisioning/unregister").with(csrf()))
            .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(started)).andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith("application/x-ndjson"))
            .andExpect(content().string(containsString("ONU descadastrada na OLT.")));
        verify(inventory).changeProvisioning(org.mockito.ArgumentMatchers.eq(7L),
            org.mockito.ArgumentMatchers.eq(false), org.mockito.ArgumentMatchers.any());
    }

    @Test void streamsDatacomAuthorizationWithEditedFields() throws Exception {
        var started = mvc.perform(post("/api/clients/fiber/7/provisioning/authorize").with(csrf())
                .param("name", "cliente.7").param("number", "39")
                .param("mac", "DACMED65DF32").param("pon", "1/1/1").param("vlan", "259").param("servicePort", "108"))
            .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(started)).andExpect(status().isOk())
            .andExpect(content().string(containsString("ONU autorizada na OLT.")));
        verify(inventory).authorizeOnu(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq("cliente.7"),
            org.mockito.ArgumentMatchers.eq(39), org.mockito.ArgumentMatchers.eq("DACMED65DF32"),
            org.mockito.ArgumentMatchers.eq("1/1/1"), org.mockito.ArgumentMatchers.eq(259),
            org.mockito.ArgumentMatchers.eq(108), org.mockito.ArgumentMatchers.isNull(),
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test void deletesOneOnuFromTheClientDialog() throws Exception {
        when(inventory.deleteOnus(List.of("42/1/1/1:7"))).thenReturn(1);
        mvc.perform(post("/clientes/fibra/excluir").with(csrf()).param("onu", "42/1/1/1:7")
                .param("hostId", "42", "43").param("onuStatus", "offline"))
            .andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/clientes/fibra?hostId=42&hostId=43&onuStatus=offline"))
            .andExpect(flash().attribute("notice", "ONUs excluídas: 1."));
        verify(inventory).deleteOnus(List.of("42/1/1/1:7"));
    }

    @Test void streamsStagesAndReportsConfirmedScanResults() throws Exception {
        org.mockito.Mockito.doAnswer(call -> {
            java.util.function.Consumer<FiberInventory.ScanStep> progress = call.getArgument(1);
            progress.accept(new FiberInventory.ScanStep("Identificando portas PON."));
            progress.accept(new FiberInventory.ScanStep("Gravando inventário."));
            return new FiberInventory.ScanResult(1, 0, 1);
        }).when(inventory).scan(org.mockito.ArgumentMatchers.eq("42"), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        var scan = mvc.perform(post("/olt/42/escanear/logs").with(csrf())
            .param("token", "00000000-0000-0000-0000-000000000001"))
            .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(scan)).andExpect(status().isOk())
            .andExpect(content().contentTypeCompatibleWith("application/x-ndjson"))
            .andExpect(content().string(matchesPattern("(?s).*Identificando portas PON"
                + ".*Gravando.*\"state\":\"success\".*gravado.*")));
    }

    @Test void cancelsTheActiveScanAndConfirmsCancellationInTheStream() throws Exception {
        var scanning = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        org.mockito.Mockito.doAnswer(call -> {
            scanning.countDown();
            if (!proceed.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("Timeout");
            call.<Runnable>getArgument(2).run();
            return new FiberInventory.ScanResult(0, 0, 0);
        }).when(inventory).scan(org.mockito.ArgumentMatchers.eq("42"), org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

        String token = java.util.UUID.randomUUID().toString();
        var scan = mvc.perform(post("/olt/42/escanear/logs").with(csrf()).param("token", token))
            .andExpect(request().asyncStarted()).andReturn();
        try {
            org.assertj.core.api.Assertions.assertThat(scanning.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            mvc.perform(post("/olt/42/escanear/logs/cancel").with(csrf()).param("token", token))
                .andExpect(status().isNoContent());
        } finally {
            proceed.countDown();
        }
        mvc.perform(asyncDispatch(scan)).andExpect(status().isOk())
            .andExpect(content().string(containsString("\"state\":\"cancelled\"")))
            .andExpect(content().string(not(containsString("\"state\":\"success\""))));
    }

    @Test void reportsScanResultsOnTheOltPanel() throws Exception {
        when(inventory.scan("42")).thenReturn(new FiberInventory.ScanResult(3, 1, 2));
        mvc.perform(post("/olt/42/escanear").with(csrf())).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/olt/42"))
            .andExpect(flash().attribute("notice", "3 ONUs encontradas, 1 incluídas e 2 atualizadas."));
    }

    @Test void returnsToOltPanelWhenScanFailsUnexpectedly() throws Exception {
        when(inventory.scan("42")).thenThrow(new IllegalStateException("falha simulada"));
        mvc.perform(post("/olt/42/escanear").with(csrf())).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/olt/42"))
            .andExpect(flash().attributeExists("error"));
    }
}
