package br.com.scriptping.accesspoint;

import br.com.scriptping.security.SecurityConfiguration;
import br.com.scriptping.fiber.OltMonitoring;
import br.com.scriptping.users.UserRepository;
import br.com.scriptping.users.UserService;
import br.com.scriptping.zabbix.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;

@WebMvcTest(AccessPointController.class)
@Import(SecurityConfiguration.class)
@org.springframework.security.test.context.support.WithMockUser(roles = "ADMIN")
class AccessPointPageTests {
    @Autowired MockMvc mvc;
    @MockitoBean AccessPointService service;
    @MockitoBean OltMonitoring monitoring;
    @MockitoBean UserRepository users;
    @MockitoBean UserService userService;

    @Test void rendersLatencySummaryWithSharedNavigationAndEscapedEquipmentName() throws Exception {
        when(service.pageHost("42")).thenReturn(new Host("42", "AP <teste>", "192.0.2.1", List.of()));
        mvc.perform(get("/ap/42/latency/assessment-1")).andExpect(status().isOk())
            .andExpect(content().string(containsString("Resumo dos resultados")))
            .andExpect(content().string(containsString("AP &lt;teste&gt;")))
            .andExpect(content().string(containsString("data-assessment-id=\"assessment-1\"")))
            .andExpect(content().string(containsString("Média geral dos clientes")))
            .andExpect(content().string(containsString("3 clientes com maior latência adicional")))
            .andExpect(content().string(containsString("/ap/42")));
    }
    @Test void rendersUbiquitiWithoutVersionChoiceAndUsesSharedMenu() throws Exception {
        when(service.pageHost("42")).thenReturn(new Host("42", "LiteBeam", "192.0.2.42", List.of()));
        when(service.configuration("42")).thenReturn(new AccessPointService.ConfigurationView(
            "42", "LiteBeam", "192.0.2.42", "Ubiquiti", "reader", 22, true, true, "ACTIVE", "", false));
        when(service.refreshSummary("42")).thenReturn(new AccessPointRepository.RefreshSummary(18, 0L));
        mvc.perform(get("/ap/42")).andExpect(status().isOk())
            .andExpect(content().string(containsString("id=\"ap-refresh-dialog\"")))
            .andExpect(content().string(containsString("data-scan-url=\"/api/ap/42/refresh/logs\"")))
            .andExpect(content().string(containsString("Clientes conectados")))
            .andExpect(content().string(containsString("31/12/1969 21:00")))
            .andExpect(content().string(containsString("/equipment-refresh.js")))
            .andExpect(content().string(containsString("data-manufacturer=\"Ubiquiti\"")))
            .andExpect(content().string(containsString("Ubiquiti · Access Point")))
            .andExpect(content().string(not(containsString("id=\"ap-config-host-link\""))))
            .andExpect(content().string(not(containsString("RouterOS 6.x"))))
            .andExpect(content().string(containsString("/ap-actions.js")))
            .andExpect(content().string(containsString("/host-menu.js")))
            .andExpect(content().string(not(containsString("id=\"ap-evaluate-latency\""))))
            .andExpect(content().string(not(containsString("id=\"ap-delete\""))))
            .andExpect(content().string(not(containsString("id=\"ap-settings-menu\""))));
    }

    @Test void rendersHostAndSharedNavigationWithoutExposingCredentials() throws Exception {
        when(service.pageHost("42")).thenReturn(new Host("42", "MikroTik São Paulo", "192.0.2.1", List.of()));
        when(service.host("42")).thenReturn(new Host("42", "MikroTik São Paulo", "192.0.2.1", List.of()));
        mvc.perform(get("/ap/42")).andExpect(status().isOk())
            .andExpect(content().string(containsString("MikroTik São Paulo")))
            .andExpect(content().string(containsString("data-host-id=\"42\"")))
            .andExpect(content().string(containsString("Wireless")))
            .andExpect(content().string(not(containsString("data-radio-visit"))))
            .andExpect(content().string(containsString("latency-execution-status")))
            .andExpect(content().string(containsString("latency-search")))
            .andExpect(content().string(not(containsString("latency-sidebar"))))
            .andExpect(content().string(containsString("latency-results-tab")))
            .andExpect(content().string(containsString("latency-results-panel")))
            .andExpect(content().string(containsString("latency-final-results")))
            .andExpect(content().string(not(containsString("latency-summary-link"))))
            .andExpect(content().string(not(containsString("id=\"ap-configure\""))))
            .andExpect(content().string(not(containsString("id=\"ap-config-dialog\""))))
            .andExpect(content().string(containsString("Clientes avaliados")))
            .andExpect(content().string(not(containsString("id=\"connected-clients\""))))
            .andExpect(content().string(not(containsString("id=\"weak-clients\""))))
            .andExpect(content().string(containsString("Disponibilidade Operacional")))
            .andExpect(content().string(containsString("signal-distribution")))
            .andExpect(content().string(containsString("data-url=\"/api/ap/42/monitoramento\"")))
            .andExpect(content().string(containsString("Tráfego por interface")))
            .andExpect(content().string(containsString("/equipment-traffic.js")))
            .andExpect(content().string(containsString("Tempo conectado")))
            .andExpect(content().string(not(containsString("interface-search"))))
            .andExpect(content().string(not(containsString("wireless-search"))))
            .andExpect(content().string(not(containsString("filters-toggle"))));
        mvc.perform(get("/hosts/42")).andExpect(status().isNotFound());
        when(service.candidates()).thenReturn(List.of(new Host("43", "AP candidato", "192.0.2.43", List.of())));
        mvc.perform(get("/ap")).andExpect(status().isOk())
            .andExpect(content().string(containsString("Add Access Point")))
            .andExpect(content().string(containsString("incident-equipment-import-host-picker")))
            .andExpect(content().string(containsString("AP candidato · 192.0.2.43")))
            .andExpect(content().string(not(containsString("ap-sort-available"))))
            .andExpect(content().string(not(containsString("id=\"ap-config-dialog\""))))
            .andExpect(content().string(not(containsString("Configurar Access Point:"))));
    }

    @Test void readsZabbixTrafficForRegisteredAccessPoint() throws Exception {
        when(service.pageHost("42")).thenReturn(new Host("42", "AP", "192.0.2.42", List.of()));
        when(monitoring.readTraffic("42", null)).thenReturn(new OltMonitoring.Dashboard(
            Map.of(), List.of(new OltMonitoring.Interface("2", "wlan1")), "2", false));
        mvc.perform(get("/api/ap/42/monitoramento")).andExpect(status().isOk())
            .andExpect(jsonPath("$.selectedInterface").value("2"))
            .andExpect(jsonPath("$.interfaces[0].name").value("wlan1"));
        when(monitoring.readTraffic("42", "1")).thenReturn(new OltMonitoring.Dashboard(
            Map.of(), List.of(new OltMonitoring.Interface("1", "ether1")), "1", false));
        mvc.perform(get("/api/ap/42/monitoramento").param("interfaceId", "1"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.selectedInterface").value("1"));
        verify(service, times(2)).pageHost("42");
    }

    @Test void importsSelectedHostsUsingThePageForm() throws Exception {
        mvc.perform(post("/ap").param("hostId", "42", "43")
                .with(csrf()))
            .andExpect(redirectedUrl("/ap"))
            .andExpect(flash().attributeExists("notice"));
        verify(service).define(List.of("42", "43"));
    }

    @Test @org.springframework.security.test.context.support.WithMockUser(roles = "USER")
    void normalUsersDoNotSeeConfigurationActionOrDialog() throws Exception {
        mvc.perform(get("/ap")).andExpect(status().isOk())
            .andExpect(content().string(not(containsString("Add Access Point"))));
        mvc.perform(post("/ap").param("hostId", "42").with(csrf())).andExpect(status().isForbidden());
        verify(service, never()).candidates();
        verify(service, never()).define(anyList());
        when(service.pageHost("42")).thenReturn(new Host("42", "AP", "192.0.2.1", List.of()));
        mvc.perform(get("/ap/42")).andExpect(status().isOk())
            .andExpect(content().string(not(containsString("id=\"ap-configure\""))))
            .andExpect(content().string(not(containsString("id=\"ap-config-dialog\""))))
            .andExpect(content().string(not(containsString("id=\"ap-refresh-dialog\""))));
    }
}
