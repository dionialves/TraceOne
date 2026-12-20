package br.com.scriptping.reports;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.security.SecurityConfiguration;
import br.com.scriptping.users.UserRepository;
import br.com.scriptping.users.UserService;
import java.nio.charset.Charset;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(ReportsController.class)
@Import(SecurityConfiguration.class)
@WithMockUser(roles = "ADMIN")
class ReportsPageTests {
    @Autowired MockMvc mvc;
    @MockitoBean HostRepository hosts;
    @MockitoBean OutageReport outages;
    @MockitoBean OfflineOnuReport offlineOnus;
    @MockitoBean OfflineRadioReport offlineRadio;
    @MockitoBean UserRepository users;
    @MockitoBean UserService userService;

    @Test
    @WithMockUser(roles = "USER")
    void protectsReportAndDownloadWithBackupPermissions() throws Exception {
        mvc.perform(get("/relatorios")).andExpect(status().isForbidden());
        mvc.perform(get("/relatorios/resumo-backup/pdf")).andExpect(status().isForbidden());
        mvc.perform(get("/relatorios/indisponibilidade")).andExpect(status().isForbidden());
        mvc.perform(get("/relatorios/indisponibilidade/pdf")).andExpect(status().isForbidden());
        mvc.perform(get("/relatorios/onus-offline")).andExpect(status().isForbidden());
        mvc.perform(get("/relatorios/onus-offline/pdf")).andExpect(status().isForbidden());
        mvc.perform(get("/relatorios/clientes-radio-offline")).andExpect(status().isForbidden());
        mvc.perform(get("/relatorios/clientes-radio-offline/pdf")).andExpect(status().isForbidden());
    }

    @Test
    void rendersSummaryIncludingHostsWithoutCopies() throws Exception {
        when(hosts.backupSummary()).thenReturn(List.of(
            new HostRepository.BackupSummary("Roteador 01", 5, 0, null),
            new HostRepository.BackupSummary("Roteador 02", 7, 2, 10800000L)));
        String html = mvc.perform(get("/relatorios")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(html).contains("id=\"backup-summary-dialog\"", "Resumo de backup", "Roteador 01",
            "Sem backup", "data-tone=\"missing\"", "Roteador 02", "01/01/1970 00:00:00", "Baixar relatório");
    }

    @Test
    void rendersEachCatalogDialogOnce() throws Exception {
        String html = mvc.perform(get("/relatorios")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);

        assertThat(html).contains("Consulte e exporte informações operacionais e gerenciais da sua rede.",
                "data-report-id=\"resumo-backup\"", "aria-controls=\"backup-summary-dialog\"",
                "Retenção, quantidade de cópias armazenadas e último backup dos hosts.")
            .doesNotContain("Relatórios disponíveis", "id=\"report-rows\"", "reports-pagination",
                "report-search", "data-report-count", "report-category",
                "Acompanhe o armazenamento e a retenção dos backups dos equipamentos.",
                "Investigue a indisponibilidade dos pontos monitorados.",
                "Acompanhe a situação das ONUs cadastradas nas OLTs.");
        assertThat(html.split("class=\"report-grid\"", -1)).hasSize(2);
        String grid = html.substring(html.indexOf("class=\"report-grid\""));
        grid = grid.substring(0, grid.indexOf("</div>"));
        assertThat(grid).containsSubsequence("data-report-id=\"resumo-backup\"",
            "data-report-id=\"indisponibilidade\"", "data-report-id=\"onus-offline\"",
            "data-report-id=\"clientes-radio-offline\"");
        assertThat(html.split("id=\"backup-summary-dialog\"", -1)).hasSize(2);
        assertThat(html.split("id=\"outage-report-dialog\"", -1)).hasSize(2);
        assertThat(html.split("id=\"offline-onu-dialog\"", -1)).hasSize(2);
        assertThat(html.split("id=\"offline-radio-dialog\"", -1)).hasSize(2);
        assertThat(html).contains("id=\"offline-radio-rows\"", "id=\"offline-radio-pagination\"",
            "Clientes rádio offline", "/relatorios/clientes-radio-offline/pdf");
        assertThat(html).contains("data-report-id=\"onus-offline\"", "Dias offline", "Última leitura",
            "/relatorios/onus-offline/pdf");
    }

    @Test
    void rendersNeutralIndicatorWhenAllEnabledHostsHaveBackup() throws Exception {
        when(hosts.backupSummary()).thenReturn(List.of(
            new HostRepository.BackupSummary("Roteador 01", 5, 1, 10800000L)));
        String html = mvc.perform(get("/relatorios")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(html).contains("app-modal-adaptive", "aria-describedby=\"backup-summary-dialog-subtitle\"",
                "data-tone=\"neutral\"", "id=\"backup-summary-download\"")
            .doesNotContain("data-tone=\"missing\"");
    }

    @Test
    void generatesTheOutageReportAndExportsTheSelectedPeriod() throws Exception {
        var start = java.time.LocalDateTime.parse("2026-11-01T00:00");
        var end = start.plusMinutes(5);
        when(outages.generate(start, end, OutageReport.Sort.OFFLINE, true)).thenReturn(new OutageReport.Result("Período consultado", "",
            List.of(new OutageReport.Row("POP Norte", 240_000, 60_000, 1, 1),
                new OutageReport.Row("POP Centro", 270_000, 30_000, 1, 0))));

        mvc.perform(get("/relatorios/indisponibilidade").param("inicio", start.toString()).param("fim", end.toString()).param("ordem", "OFFLINE").param("decrescente", "true"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.rows[0].name").value("POP Norte"))
            .andExpect(jsonPath("$.rows[0].fullLossMinutes").value(1));
        var response = mvc.perform(get("/relatorios/indisponibilidade/pdf")
                .param("inicio", start.toString()).param("fim", end.toString()).param("ordem", "OFFLINE").param("decrescente", "true"))
            .andExpect(status().isOk()).andExpect(content().contentType("application/pdf"))
            .andReturn().getResponse();

        String pdf = new String(response.getContentAsByteArray(), Charset.forName("windows-1252"));
        assertThat(pdf).startsWith("%PDF-1.4").contains("Indisponibilidade por POP", "Período consultado", "(00:01:00)")
            .containsSubsequence("(POP Norte)", "(POP Centro)").doesNotContain("(Host)", "(IP)", "Tempos médios dos hosts", "America/Sao_Paulo");
    }

    @Test
    void listsOfflineOnusAndDownloadsTheReport() throws Exception {
        when(offlineOnus.generate(org.mockito.ArgumentMatchers.any())).thenReturn(new OfflineOnuReport.Result(List.of(
            new OfflineOnuReport.Row("cliente.1", "OLT Centro", "1/1/1 - 5", 0L, "01/01/1970 00:00:00",
                15L, 0L, "01/01/1970 00:00:00"))));
        mvc.perform(get("/relatorios/onus-offline")).andExpect(status().isOk())
            .andExpect(jsonPath("$.rows[0].login").value("cliente.1"))
            .andExpect(jsonPath("$.rows[0].days").value(15));
        var response = mvc.perform(get("/relatorios/onus-offline/pdf")).andExpect(status().isOk())
            .andExpect(content().contentType("application/pdf")).andReturn().getResponse();
        assertThat(response.getHeader("Content-Disposition")).contains("onus-offline_");
        assertThat(new String(response.getContentAsByteArray(), Charset.forName("windows-1252")))
            .startsWith("%PDF-1.4").contains("ONUs offline", "cliente.1", "OLT Centro", "(15)", "Total de ONUs: 1");
    }

    @Test
    void listsOfflineRadioClientsAndDownloadsTheReport() throws Exception {
        when(offlineRadio.generate(org.mockito.ArgumentMatchers.any())).thenReturn(new OfflineRadioReport.Result(List.of(
            new OfflineRadioReport.Row("cliente.radio", "AP Centro", 0L, "01/01/1970 00:00:00",
                15L, 0L, "01/01/1970 00:00:00"))));
        mvc.perform(get("/relatorios/clientes-radio-offline")).andExpect(status().isOk())
            .andExpect(jsonPath("$.rows[0].login").value("cliente.radio"))
            .andExpect(jsonPath("$.rows[0].ap").value("AP Centro"))
            .andExpect(jsonPath("$.rows[0].days").value(15));
        var response = mvc.perform(get("/relatorios/clientes-radio-offline/pdf")).andExpect(status().isOk())
            .andExpect(content().contentType("application/pdf")).andReturn().getResponse();
        assertThat(response.getHeader("Content-Disposition")).contains("clientes-radio-offline_");
        assertThat(new String(response.getContentAsByteArray(), Charset.forName("windows-1252")))
            .startsWith("%PDF-1.4").contains("Clientes rádio offline", "cliente.radio", "AP Centro", "(15)", "Total de clientes: 1")
            .doesNotContain("PON/Número");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 3, 250, 1250})
    void downloadsAllRowsWithRepeatedHeadersAndOneTotal(int count) throws Exception {
        String longName = "Estação (São João) \\ " + "Equipamento em operação ".repeat(10) + "Fim-da-linha";
        when(hosts.backupSummary()).thenReturn(IntStream.rangeClosed(1, count)
            .mapToObj(index -> new HostRepository.BackupSummary(index == 1 ? longName : "Estação " + index,
                5, index == 1 ? 0 : 1, index == 1 ? null : 10800000L)).toList());
        var response = mvc.perform(get("/relatorios/resumo-backup/pdf")).andExpect(status().isOk())
            .andExpect(content().contentType("application/pdf")).andReturn().getResponse();

        assertThat(response.getHeader("Content-Disposition"))
            .matches("attachment; filename=\"resumo-backup_[0-9-]{10}_[0-9-]{8}\\.pdf\"");
        String pdf = new String(response.getContentAsByteArray(), Charset.forName("windows-1252"));
        var pageCount = java.util.regex.Pattern.compile("/Count (\\d+)").matcher(pdf);
        assertThat(pageCount.find()).isTrue();
        int pages = Integer.parseInt(pageCount.group(1));
        assertThat(pages > 1).isEqualTo(count >= 250);
        assertThat(pdf).startsWith("%PDF-1.4").contains("/BaseFont /Helvetica", "/Subtype /Image", "(Usuário: user)")
            .doesNotContain("/Courier");
        assertThat(pdf.split("\\(Último backup\\)", -1)).hasSize(pages + 1);
        assertThat(pdf.split("\\(Emissão: ", -1)).hasSize(pages + 1);
        assertThat(pdf.split("\\(Hosts habilitados\\)", -1)).hasSize(2);
        assertThat(pdf.split("\\(Total de hosts: ", -1)).hasSize(2);
        assertThat(pdf).contains("(Página " + pages + " de " + pages + ")", "(Total de hosts: " + ReportPdf.number(count) + ")");
        if (count == 0) assertThat(pdf).contains("(Nenhum host habilitado para backup.)");
        if (count > 0) assertThat(pdf).contains("São João", "Fim-da-linha", "(–)");
        if (count > 1) assertThat(pdf).contains("(01/01/1970 00:00:00)");
        for (int index = 2; index <= count; index++) assertThat(pdf).contains("(Estação " + index + ")");
    }
}
