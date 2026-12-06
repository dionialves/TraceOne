package br.com.scriptping.ipam;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.hosts.ManagedHost;
import br.com.scriptping.maps.MapZabbixReadings;
import br.com.scriptping.equipment.EquipmentProvider.Connection;
import br.com.scriptping.vsolution.VsolutionTelnet;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:ipam;DB_CLOSE_DELAY=-1", "spring.datasource.username=sa", "spring.datasource.password=",
    "collector.enabled=false", "zabbix.url=", "zabbix.username=", "zabbix.password="
})
@AutoConfigureMockMvc
@Transactional
class IpamTests {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired HostRepository hosts;
    @Autowired br.com.scriptping.scheduling.TaskCatalog tasks;
    @MockitoBean MapZabbixReadings interfaces;
    @MockitoBean br.com.scriptping.ubiquiti.UbiquitiSsh ssh;
    @MockitoBean br.com.scriptping.mimosa.MimosaHttps mimosa;
    @MockitoBean VsolutionTelnet vsolution;
    @Autowired br.com.scriptping.hosts.HostSecrets secrets;

    @Test
    @WithMockUser(roles = "ADMIN")
    void previewsAndImportsVsolutionConfigurationViaTheSavedTelnetPort() throws Exception {
        String hostId = "406";
        String ip = "192.0.2.6";
        hosts.put(new ManagedHost(hostId, "OLT EPON", "OLT EPON", List.of(), List.of(), null,
            ip, "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        hosts.configure(hostId, new HostRepository.Credentials("V-Solution", "teste", secrets.encrypt("senha"),
            null, true, "ACTIVE", null, ip, false, null), new HostRepository.TerminalPorts(22, 2323));
        when(vsolution.runningConfiguration(org.mockito.ArgumentMatchers.eq(ip),
                org.mockito.ArgumentMatchers.eq(new Connection("teste", "senha", 2323)),
                org.mockito.ArgumentMatchers.any(Runnable.class), org.mockito.ArgumentMatchers.anyInt()))
            .thenReturn("""
                !
                interface vlan 632
                ip address 198.51.100.6/24
                exit
                !
                interface epon 0/1
                exit
                !
                """);

        assertThat(page("/ipam/ipaddresses").split("id=\"ipam-scan-dialog\"", 2)[1]).contains(">OLT EPON</option>");
        var session = new MockHttpSession();
        String body = mvc.perform(post("/api/ipam/interface-discovery").session(session).with(csrf()).param("hostId", hostId))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.zabbixFallback").value(false))
            .andExpect(jsonPath("$.rows[0].cidr").value("198.51.100.6/24"))
            .andExpect(jsonPath("$.rows[0].vid").value(632))
            .andExpect(jsonPath("$.physicalPorts[0]").value("epon 0/1"))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        include(session, com.jayway.jsonpath.JsonPath.read(body, "$.token"), "0", 1);
        assertThat(page("/ipam/ipaddresses/rows")).contains("198.51.100.6/24", "vlan 632");
    }

    @Test
    void scheduledDiscoveryImportsEquipmentVlansAndUsesZabbixForUnverifiedCredentials() throws Exception {
        for (int index = 1; index <= 3; index++) {
            String id = "90" + index;
            hosts.put(new ManagedHost(id, id, id, List.of(), List.of(), null,
                index == 1 ? "" : "192.0.2." + index, "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        }
        jdbc.update("""
            INSERT INTO host_authentication (host_id, manufacturer, api_login, api_password, api_port,
                enabled, connection_status, verified_ip)
            VALUES ('902', 'Digistar', 'teste', ?, 443, TRUE, 'PENDING', NULL),
                   ('903', 'Digistar', 'teste', ?, 443, TRUE, 'ACTIVE', '192.0.2.3')
            """, secrets.encrypt("senha"), secrets.encrypt("senha"));
        var link = org.mockito.Mockito.mock(br.com.scriptping.ubiquiti.UbiquitiSsh.Link.class);
        when(ssh.connect("192.0.2.3", new br.com.scriptping.equipment.EquipmentProvider.Connection("teste", "senha", 22)))
            .thenReturn(link);
        when(link.digistarAddresses()).thenReturn("""
            Address           VLAN   MAC                Type
            198.51.100.3/24   632    40:bf:17:19:09:33  in-band
            """);

        var task = tasks.require("ipam-host-discovery");
        assertThat(task.execute(Map.of()).partial()).isTrue();
        assertThat(jdbc.queryForObject("SELECT interface_name FROM ipam_discovered_address WHERE host_id='902'", String.class))
            .isEqualTo("Interface Zabbix");
        assertThat(jdbc.queryForObject("SELECT vlan_vid FROM ipam_discovered_address WHERE host_id='903'", Integer.class))
            .isEqualTo(632);
        org.mockito.Mockito.verify(ssh).connect("192.0.2.3",
            new br.com.scriptping.equipment.EquipmentProvider.Connection("teste", "senha", 22));
        org.mockito.Mockito.verifyNoMoreInteractions(ssh);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void mimosaUsesManagementPageAndPreservesVidWhenVlanCouldNotBeRead() throws Exception {
        hosts.put(new ManagedHost("321", "radio", "Mimosa", List.of(), List.of(), null,
            "192.0.2.3", "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        jdbc.update("""
            INSERT INTO host_authentication (host_id, manufacturer, api_login, api_password, api_port,
                enabled, connection_status, verified_ip)
            VALUES ('321', 'Mimosa', 'configure', ?, 443, TRUE, 'ACTIVE', '192.0.2.3')
            """, secrets.encrypt("senha"));
        when(mimosa.dashboard("192.0.2.3", 443, "senha", false)).thenThrow(new IllegalArgumentException("Invalid dashboard"));
        String page = """
            <div>IP Address <span>Current: 192.0.2.3</span></div>
            <div>Netmask <span>Current: 255.255.255.128</span></div>
            """;
        when(mimosa.managementPage("192.0.2.3", 443, "senha")).thenReturn(page);
        when(mimosa.backup(org.mockito.ArgumentMatchers.eq("192.0.2.3"), org.mockito.ArgumentMatchers.eq(443),
            org.mockito.ArgumentMatchers.eq("senha"), org.mockito.ArgumentMatchers.any(Runnable.class),
            org.mockito.ArgumentMatchers.eq(10))).thenReturn("""
                <ManagementVLAN>
                  EnableVLAN=1
                  VLANId=633
                  RemoteEnableVLAN=1
                  RemoteVLANId=604
                  LLAMgmt=1
                """.getBytes(StandardCharsets.UTF_8)).thenThrow(new java.io.IOException("Download indisponível"));
        var session = new MockHttpSession();
        include(session, preview(session, 1, false), "0", 1);
        String incomplete = mvc.perform(post("/api/ipam/interface-discovery").session(session).with(csrf()).param("hostId", "321"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.vlanRead").value(false))
            .andExpect(jsonPath("$.rows[0].cidr").value("192.0.2.3/25"))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        include(session, com.jayway.jsonpath.JsonPath.read(incomplete, "$.token"), "0", 0);
        assertThat(jdbc.queryForObject("SELECT vlan_vid FROM ipam_discovered_address WHERE host_id='321'", Integer.class))
            .isEqualTo(633);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void offersAuthenticatedManufacturersAndImportsDigistarVlanFromThePreview() throws Exception {
        var manufacturers = List.of("Mimosa", "Digistar", "Datacom", "Ubiquiti", "Cisco");
        for (int index = 0; index < manufacturers.size(); index++) {
            String manufacturer = manufacturers.get(index);
            String id = Integer.toString(401 + index);
            hosts.put(new ManagedHost(id, manufacturer, manufacturer, List.of(), List.of(), null,
                "192.0.2.3", "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
            jdbc.update("""
                INSERT INTO host_authentication (host_id, manufacturer, api_login, api_password, api_port,
                    enabled, connection_status, verified_ip)
                VALUES (?, ?, 'teste', ?, 443, TRUE, 'ACTIVE', '192.0.2.3')
                """, id, manufacturer, secrets.encrypt("senha"));
        }
        assertThat(page("/ipam/ipaddresses").split("id=\"ipam-scan-dialog\"", 2)[1])
            .contains(">Mimosa</option>", ">Digistar</option>", ">Datacom</option>", ">Ubiquiti</option>", ">Cisco</option>");

        var link = org.mockito.Mockito.mock(br.com.scriptping.ubiquiti.UbiquitiSsh.Link.class);
        when(ssh.connect("192.0.2.3", new br.com.scriptping.equipment.EquipmentProvider.Connection("teste", "senha", 22)))
            .thenReturn(link);
        when(link.digistarAddresses()).thenReturn("""
            Address           VLAN   MAC                Type
            198.51.100.3/24   632    40:bf:17:19:09:33  in-band
            """);
        var session = new MockHttpSession();
        String body = mvc.perform(post("/api/ipam/interface-discovery").session(session).with(csrf()).param("hostId", "402"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.zabbixFallback").value(false))
            .andExpect(jsonPath("$.rows[0].cidr").value("198.51.100.3/24"))
            .andExpect(jsonPath("$.rows[0].interfaceName").value("in-band VLAN 632"))
            .andExpect(jsonPath("$.rows[0].vid").value(632))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        include(session, com.jayway.jsonpath.JsonPath.read(body, "$.token"), "0", 1);
        assertThat(page("/ipam/ipaddresses/rows")).contains("198.51.100.3/24", "in-band VLAN 632");
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void previewsAndImportsTheZabbixIpWhenCredentialsAreMissing() throws Exception {
        hosts.put(new ManagedHost("321", "router", "Roteador sem credenciais", List.of(), List.of(), "10",
            "2001:db8::3", "router.example", false, "161", 2, "", true, null, true, 0, 0, "", ""));
        assertThat(page("/ipam/ipaddresses")).contains("value=\"321\">Roteador sem credenciais</option>");
        var session = new MockHttpSession();
        String body = mvc.perform(post("/api/ipam/interface-discovery").session(session).with(csrf()).param("hostId", "321"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.zabbixFallback").value(true))
            .andExpect(jsonPath("$.rows.length()").value(1))
            .andExpect(jsonPath("$.rows[0].cidr").value("2001:db8::3/128"))
            .andExpect(jsonPath("$.rows[0].interfaceName").value("Interface Zabbix"))
            .andExpect(jsonPath("$.rows[0].vid").value(org.hamcrest.Matchers.nullValue()))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        org.mockito.Mockito.verifyNoInteractions(ssh);
        String token = com.jayway.jsonpath.JsonPath.read(body, "$.token");
        include(session, token, "0", 1);
        include(session, token, "0", 0);
        assertThat(page("/ipam/ipaddresses/rows")).contains("2001:db8::3/128", "Interface Zabbix");
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void reportsAnActionableErrorWhenTheStoredPasswordCannotBeRead() throws Exception {
        hosts.put(new ManagedHost("321", "router", "Roteador", List.of(), List.of(), null,
            "192.0.2.3", "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        jdbc.update("""
            INSERT INTO host_authentication (host_id, manufacturer, api_login, api_password, api_port,
                enabled, connection_status, verified_ip)
            VALUES ('321', 'MikroTik', 'teste', 'senha-invalida', NULL, TRUE, 'ACTIVE', '192.0.2.3')
            """);
        mvc.perform(post("/api/ipam/interface-discovery").with(csrf()).param("hostId", "321"))
            .andExpect(status().isConflict())
            .andExpect(content().string(
                "Não foi possível ler a senha cadastrada. Confira a chave de proteção do app ou informe a senha novamente no host."));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void rendersDiscoveredAddressesAndUsesThemInPrefixInventory() throws Exception {
        hosts.put(new ManagedHost("321", "router", "Roteador", List.of(), List.of(), null,
            "192.0.2.3", "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        write("/api/ipam/prefixes", """
            {"cidr":"10.20.8.0/24","purpose":"MANAGEMENT","status":"ACTIVE"}
            """, 204);
        jdbc.update("""
            INSERT INTO host_authentication (host_id, manufacturer, api_login, api_password, enabled, connection_status, verified_ip)
            VALUES ('321', 'MikroTik', 'teste', ?, TRUE, 'ACTIVE', '192.0.2.3')
            """, secrets.encrypt("teste"));
        jdbc.update("UPDATE app_host SET ssh_port=2300 WHERE host_id='321'");
        var link = org.mockito.Mockito.mock(br.com.scriptping.ubiquiti.UbiquitiSsh.Link.class);
        when(ssh.connect("192.0.2.3", new br.com.scriptping.equipment.EquipmentProvider.Connection("teste", "teste", 2300)))
            .thenThrow(new com.jcraft.jsch.JSchException("Connection refused"))
            .thenThrow(new com.jcraft.jsch.JSchException("Auth fail"))
            .thenReturn(link);
        when(link.routerOsVlans()).thenReturn("IPAM-BEGIN\nGerência POP\t238\nSem endereço\t932\nIPAM-END\n");
        when(link.routerOsAddresses(false)).thenReturn(
            "IPAM-BEGIN\n10.20.8.10/24\tGerência POP\n10.20.8.11/24\tGerência POP\n10.20.8.99/24\tGerência POP\n"
                + "169.254.229.11/16\tGerência POP\n169.254.1.2/24\tGerência POP\nIPAM-END\n");
        when(link.routerOsAddresses(true)).thenReturn(
            "IPAM-BEGIN\n2001:db8::1/64\tbridge\nfe80::a55:31ff:fe92:8b5d/64\tbridge\nfebf::1/64\tbridge\nIPAM-END\n");
        mvc.perform(get("/ipam/interfaces")).andExpect(redirectedUrl("/ipam/ipaddresses"));
        var session = new MockHttpSession();
        for (int attempt = 0; attempt < 2; attempt++) {
            mvc.perform(post("/api/ipam/interface-discovery").session(session).with(csrf()).param("hostId", "321"))
                .andExpect(status().isBadGateway())
                .andExpect(content().string(
                    "Falha ao ler os endereços ou VLANs via SSH na porta 2300. Verifique o acesso e as permissões do RouterOS."));
        }
        String token = preview(session, 4, true);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ipam_discovered_address", Integer.class)).isZero();
        include(session, token, "0,1,3", 3);
        include(session, token, "0,1,3", 0);
        assertThat(page("/ipam/ipaddresses/rows")).containsSubsequence(
            ">10.20.8.10/24</button>", ">Gerência POP</td>", ">238</span>")
            .doesNotContain(">932</span>", "10.20.8.99", "<html");
        write("/api/ipam/vlans", """
            {"vid":"238","domain":"Backbone","name":"PPPoE","purpose":"PPPOE","status":"ACTIVE"}
            """, 204);
        long vlanId = jdbc.queryForObject("SELECT id FROM ipam_vlan WHERE vid=238", Long.class);
        assertThat(page("/ipam/ipaddresses")).containsSubsequence(
            ">IP Address</th>", ">Host</th>", ">Interface</th>", ">VID</th>", ">Prefixo</th>", ">VLAN</th>", ">Conflito</th>",
            ">10.20.8.10/24</button>", ">Roteador</a>", ">Gerência POP</td>", "href=\"/ipam/vlans/" + vlanId + "\"", ">238</a>");
        createPrefix("10.20.0.0/16");
        assertThat(page("/ipam/ipaddresses")).contains(
            "href=\"/ipam/redes/" + prefixId("10.20.8.0/24") + "\">10.20.8.0/24</a>",
            "data-ipam-host-link=\"321\"", "data-ipam-host-address=\"192.0.2.3\"", "id=\"host-dialog\"",
            "VLAN: vinculada", ">Não</td>", "Prefixo não encontrado", "VLAN: não detectada", "Última atualização")
            .doesNotContain("href=\"/ipam/redes/" + prefixId("10.20.0.0/16") + "\"");
        long readAt = jdbc.queryForObject("""
            SELECT last_read_at FROM ipam_discovered_address WHERE address='2001:db8::1'
            """, Long.class);
        assertThat(readAt).isPositive();
        write("/api/ipam/vlans", """
            {"vid":"238","domain":"Outro domínio","name":"Outra VLAN","purpose":"PPPOE","status":"ACTIVE"}
            """, 204);
        assertThat(page("/ipam/ipaddresses")).contains("VLAN: VID duplicado")
            .doesNotContain("href=\"/ipam/vlans/" + vlanId + "\"");
        jdbc.update("""
            INSERT INTO ipam_discovered_address (host_id, interface_name, address, prefix_length)
            VALUES ('321', 'outra interface', '10.20.8.10', 24)
            """);
        assertThat(page("/ipam/ipaddresses")).contains(">Sim</td>");
        assertThat(page("/ipam/ipaddresses")).contains("Roteador", "Gerência POP", "10.20.8.10/24",
            "10.20.8.11/24", "2001:db8::1/64", "id=\"ipam-scan-submit\"", "name=\"_csrf\"")
            .doesNotContain("fe80::a55:31ff:fe92:8b5d", "febf::1");
        String detail = "/ipam/redes/" + prefixId("10.20.8.0/24") + "?aba=ips";
        assertThat(page(detail)).contains("10.20.8.10", "10.20.8.11", "Gerência POP", "Equipamento");
        var manualPath = "/api/ipam/manual-interface-addresses";
        var manualForm = post(manualPath).with(csrf()).param("cidr", "10.20.8.12/24")
            .param("prefixId", Long.toString(prefixId("10.20.8.0/24")))
            .param("hostId", "321").param("interfaceName", "ether-1").param("vid", "238");
        mvc.perform(manualForm).andExpect(status().isNoContent());
        long manualId = jdbc.queryForObject("SELECT id FROM ipam_manual_interface_address WHERE address='10.20.8.12'", Long.class);
        mvc.perform(post(manualPath).with(csrf()).param("id", Long.toString(manualId)).param("cidr", "10.20.8.12/25")
            .param("hostId", "321").param("interfaceName", "ether_2").param("vid", "238")).andExpect(status().isNoContent());
        mvc.perform(post(manualPath).with(csrf()).param("cidr", "10.20.8.12/24")
            .param("hostId", "321").param("interfaceName", "ether 2")).andExpect(status().isBadRequest());
        mvc.perform(post(manualPath).with(csrf()).param("cidr", "10.20.8.12/24")
            .param("hostId", "321").param("interfaceName", "ether2").param("vid", "4095")).andExpect(status().isBadRequest());
        long manualUpdatedAt = jdbc.queryForObject("SELECT updated_at FROM ipam_manual_interface_address WHERE id=?", Long.class, manualId);
        assertThat(manualUpdatedAt).isPositive();
        assertThat(page("/ipam/ipaddresses")).contains("10.20.8.12/25", "ether_2", "data-id=\"" + manualId + "\"",
            "aria-label=\"Manual\"", "aria-label=\"Leitura automática\"", "id=\"ipam-manual-dialog\"");
        when(link.routerOsAddresses(false)).thenReturn("IPAM-BEGIN\n10.20.8.11/24\tGerência POP\nIPAM-END\n");
        when(link.routerOsAddresses(true)).thenThrow(new java.io.IOException("bad command name address"));
        when(link.routerOsVlans()).thenReturn("IPAM-BEGIN\nGerência POP\t632\nIPAM-END\n");
        jdbc.update("UPDATE ipam_discovered_address SET last_read_at=1 WHERE address='10.20.8.11'");
        include(session, preview(session, 1, false), "0", 0);
        assertThat(jdbc.queryForObject("""
            SELECT last_read_at FROM ipam_discovered_address WHERE address='10.20.8.11'
            """, Long.class)).isGreaterThan(1L);
        assertThat(jdbc.queryForObject("""
            SELECT vlan_vid FROM ipam_discovered_address WHERE address='10.20.8.11'
            """, Integer.class)).isEqualTo(632);
        assertThat(page("/ipam/ipaddresses")).contains("2001:db8::1/64");
        assertThat(jdbc.queryForObject("""
            SELECT last_read_at FROM ipam_discovered_address WHERE address='2001:db8::1'
            """, Long.class)).isEqualTo(readAt);
        assertThat(jdbc.queryForObject("SELECT updated_at FROM ipam_manual_interface_address WHERE id=?", Long.class, manualId))
            .isEqualTo(manualUpdatedAt);
        assertThat(page(detail)).contains("10.20.8.12", "ether_2");
        assertThat(page("/ipam/ipaddresses")).contains("10.20.8.11/24").contains("10.20.8.10/24");
        mvc.perform(delete(manualPath + "/" + manualId).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(delete(manualPath + "/" + manualId).with(csrf())).andExpect(status().isNotFound());
        assertThat(page("/ipam/ipaddresses")).contains("10.20.8.11/24").doesNotContain("10.20.8.12/25");
        var deleteScanned = delete("/api/ipam/interface-discovery/addresses").with(csrf())
            .param("hostId", "321").param("interfaceName", "Gerência POP")
            .param("address", "10.20.8.10").param("prefixLength", "24");
        mvc.perform(deleteScanned).andExpect(status().isNoContent());
        mvc.perform(deleteScanned).andExpect(status().isNotFound());
        assertThat(jdbc.queryForList("""
            SELECT interface_name FROM ipam_discovered_address WHERE address='10.20.8.10'
            """, String.class)).isEmpty();
        mvc.perform(manualForm).andExpect(status().isNoContent());
        long bulkManualId = jdbc.queryForObject(
            "SELECT id FROM ipam_manual_interface_address WHERE address='10.20.8.12'", Long.class);
        mvc.perform(post("/api/ipam/interface-addresses/bulk-delete").with(csrf())
                .contentType("application/json").content("""
                    [{"manualId":"%d"},{"hostId":"321","interfaceName":"Gerência POP",
                      "address":"10.20.8.11","prefixLength":24}]
                    """.formatted(bulkManualId)))
            .andExpect(status().isNoContent());
        assertThat(page("/ipam/ipaddresses/rows"))
            .doesNotContain("10.20.8.10/24", "10.20.8.11/24", "10.20.8.12/24");
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
            IpamInterfaceDiscovery.parse("321", "IPAM-BEGIN\n10.20.8.10/24\tGerência POP", Map.of()));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void discoveryRulesExcludePppoeFromPreviewAndScheduledImport() throws Exception {
        hosts.put(new ManagedHost("321", "router", "Roteador", List.of(), List.of(), null,
            "192.0.2.3", "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        jdbc.update("""
            INSERT INTO host_authentication (host_id, manufacturer, api_login, api_password, enabled, connection_status, verified_ip)
            VALUES ('321', 'MikroTik', 'teste', ?, TRUE, 'ACTIVE', '192.0.2.3')
            """, secrets.encrypt("teste"));
        jdbc.update("UPDATE app_host SET ssh_port=2300 WHERE host_id='321'");
        var link = org.mockito.Mockito.mock(br.com.scriptping.ubiquiti.UbiquitiSsh.Link.class);
        when(ssh.connect("192.0.2.3", new br.com.scriptping.equipment.EquipmentProvider.Connection("teste", "teste", 2300)))
            .thenReturn(link);
        when(link.routerOsVlans()).thenReturn("IPAM-BEGIN\nIPAM-END\n");
        when(link.routerOsAddresses(false)).thenReturn("""
            IPAM-BEGIN
            10.20.8.10/24\tbridge
            10.20.8.11/24\t<pppoe-cliente>
            IPAM-END
            """);
        when(link.routerOsAddresses(true)).thenReturn("IPAM-BEGIN\nIPAM-END\n");

        assertThat(page("/ipam/ipaddresses")).contains("ipam-scan-config-tab", "&lt;pppoe-*")
            .doesNotContain("ipam-scan-rules-enabled");
        tasks.require("ipam-host-discovery").execute(Map.of());
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .containsExactlyInAnyOrder("bridge", "<pppoe-cliente>");
        jdbc.update("""
            INSERT INTO ipam_manual_interface_address (host_id, interface_name, address, prefix_length, updated_at)
            VALUES ('321', '<pppoe-manual>', '10.20.8.12', 24, 0)
            """);
        String rules = "/api/ipam/interface-discovery/rules";
        jdbc.update("""
            INSERT INTO ipam_discovery_rule (operator, operand)
            VALUES ('PATTERN', '<pppoe-*'), ('PATTERN', '<pppoe-*')
            """);
        long revision = jdbc.queryForObject("SELECT revision FROM ipam_discovery_settings", Long.class);
        mvc.perform(get(rules))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.rules.length()").value(1))
            .andExpect(jsonPath("$.rules[0].field").value("INTERFACE"))
            .andExpect(jsonPath("$.rules[0].value").value("<pppoe-*"));

        preview(new MockHttpSession(), 1, true);
        tasks.require("ipam-host-discovery").execute(Map.of());
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .containsExactly("bridge");

        String excludeBoth = """
            {"revision":%d,"rules":[
                {"operator":"PATTERN","value":"<pppoe-*"},
                {"operator":"EQUALS","value":"bridge"}
            ]}
            """.formatted(revision);
        mvc.perform(put(rules).with(csrf()).contentType("application/json").content(excludeBoth))
            .andExpect(status().isNoContent());
        var session = new MockHttpSession();
        String token = preview(session, 0, true);
        mvc.perform(post("/api/ipam/interface-discovery/include").session(session).with(csrf())
                .contentType("application/json").content("""
                    {"token":"%s","selected":[]}
                    """.formatted(token)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.removed").value(1));
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .isEmpty();
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_manual_interface_address WHERE host_id='321'", String.class))
            .containsExactly("<pppoe-manual>");
        mvc.perform(put(rules).with(csrf()).contentType("application/json").content("""
            {"revision":%d,"rules":[
                {"operator":"EQUALS","value":"bridge"},
                {"operator":"EQUALS","value":" bridge "}
            ]}
            """.formatted(revision + 1)))
            .andExpect(status().isBadRequest());
        preview(new MockHttpSession(), 0, true);
        mvc.perform(put(rules).with(csrf()).contentType("application/json").content(excludeBoth))
            .andExpect(status().isConflict());

        mvc.perform(put(rules).with(csrf()).contentType("application/json").content("""
            {"revision":%d,"rules":[]}
            """.formatted(revision + 1)))
            .andExpect(status().isNoContent());
        preview(new MockHttpSession(), 2, true);
        tasks.require("ipam-host-discovery").execute(Map.of());
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .containsExactlyInAnyOrder("bridge", "<pppoe-cliente>");

        // A row unchecked in the manual preview still proves its interface was found.
        var partialSession = new MockHttpSession();
        include(partialSession, preview(partialSession, 2, true), "0", 0);
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .containsExactlyInAnyOrder("bridge", "<pppoe-cliente>");

        when(link.routerOsAddresses(false)).thenReturn("""
            IPAM-BEGIN
            10.20.8.10/24\tbridge
            10.20.8.13/24\tbridge
            10.20.8.11/24\t<pppoe-cliente>
            IPAM-END
            """);
        tasks.require("ipam-host-discovery").execute(Map.of());
        String ipRule = """
            {"revision":%d,"rules":[{"field":"IP_ADDRESS","operator":"EQUALS","value":"%s"}]}
            """;
        mvc.perform(put(rules).with(csrf()).contentType("application/json")
                .content(ipRule.formatted(revision + 2, "10.20.8.10")))
            .andExpect(status().isBadRequest());
        mvc.perform(put(rules).with(csrf()).contentType("application/json")
                .content(ipRule.formatted(revision + 2, "10.20.8.10/24")))
            .andExpect(status().isNoContent());
        var ipSession = new MockHttpSession();
        include(ipSession, preview(ipSession, 2, true), "0,1", 0);
        assertThat(jdbc.queryForList("SELECT address FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .containsExactlyInAnyOrder("10.20.8.11", "10.20.8.13");

        mvc.perform(put(rules).with(csrf()).contentType("application/json")
                .content(ipRule.formatted(revision + 3, "10.20.8.13/24")))
            .andExpect(status().isNoContent());
        tasks.require("ipam-host-discovery").execute(Map.of());
        assertThat(jdbc.queryForList("SELECT address FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .containsExactlyInAnyOrder("10.20.8.10", "10.20.8.11");

        // A completed, empty equipment scan removes the remaining automatic records.
        when(link.routerOsAddresses(false)).thenReturn("IPAM-BEGIN\nIPAM-END\n");
        tasks.require("ipam-host-discovery").execute(Map.of());
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_discovered_address WHERE host_id='321'", String.class))
            .isEmpty();
        assertThat(jdbc.queryForList("SELECT interface_name FROM ipam_manual_interface_address WHERE host_id='321'", String.class))
            .containsExactly("<pppoe-manual>");
    }

    private String preview(MockHttpSession session, int rows, boolean ipv6Read) throws Exception {
        String body = mvc.perform(post("/api/ipam/interface-discovery").session(session).with(csrf()).param("hostId", "321"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.rows.length()").value(rows))
            .andExpect(jsonPath("$.ipv6Read").value(ipv6Read))
            .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return com.jayway.jsonpath.JsonPath.read(body, "$.token");
    }

    private void include(MockHttpSession session, String token, String selected, int inserted) throws Exception {
        mvc.perform(post("/api/ipam/interface-discovery/include").session(session).with(csrf())
                .contentType("application/json").content("""
                    {"token":"%s","selected":[%s]}
                    """.formatted(token, selected)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.inserted").value(inserted));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void documentsVlanNetworksAndEquipment() throws Exception {
        String vlan = """
            {"vid":"238","domain":"Backbone","name":"PPPoE Norte","purpose":"PPPOE","status":"ACTIVE"}
            """;
        write("/api/ipam/vlans", vlan, 204);
        write("/api/ipam/vlans", vlan.replace("Backbone", "BACKBONE"), 409);
        write("/api/ipam/vlans", vlan.replace("Backbone", "Rede isolada"), 204);
        long id = jdbc.queryForObject("SELECT id FROM ipam_vlan WHERE domain='backbone'", Long.class);
        String path = "/api/ipam/vlans/" + id;

        String prefix = """
            {"cidr":"2001:DB8:0000::/48","gateway":"2001:db8::1","vlanId":"%d",
             "name":"Bloco Norte","purpose":"PPPOE","status":"ACTIVE"}
            """.formatted(id);
        write("/api/ipam/prefixes", prefix, 204);
        write("/api/ipam/prefixes", prefix.replace("2001:DB8:0000::/48", "2001:db8::/48"), 409);
        write("/api/ipam/prefixes", prefix.replace("2001:db8::1", "2001:db9::1"), 400);
        write("/api/ipam/prefixes", """
            {"cidr":"10.20.8.0/24","name":"Gerência","purpose":"MANAGEMENT","status":"ACTIVE","vlanId":null}
            """, 204);

        hosts.put(new ManagedHost("321", "sw-norte", "Switch Norte", List.of(), List.of(), null,
            "192.0.2.3", "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        when(interfaces.discover("321", true)).thenReturn(List.of(Map.of("name", "sfp1")));
        mvc.perform(get("/api/ipam/interfaces/321")).andExpect(status().isOk()).andExpect(jsonPath("$[0]").value("sfp1"));
        String membership = """
            {"hostId":"321","interfaceName":"sfp1","mode":"TAGGED","description":"Uplink"}
            """;
        write(path + "/interfaces", membership, 204);
        write(path + "/interfaces", membership, 409);
        mvc.perform(delete(path).with(csrf())).andExpect(status().isConflict());
        mvc.perform(delete("/api/ipam/prefixes/" + prefixId("2001:db8::/48")).with(csrf()))
            .andExpect(status().isConflict());

        assertThat(page("/ipam/redes")).contains("10.20.8.0/24", "2001:db8::/48", "id=\"ipam-dialog\"");
        assertThat(page("/ipam/vlans")).contains("PPPoE Norte", "backbone", "rede isolada");
        long isolatedId = jdbc.queryForObject("SELECT id FROM ipam_vlan WHERE domain='rede isolada'", Long.class);
        write("/api/ipam/vlans/bulk-delete", "[\"" + isolatedId + "\"]", 204);
        assertThat(page("/ipam/vlans")).contains("data-ipam-bulk-all", "backbone").doesNotContain("rede isolada");
        assertThat(page("/ipam/vlans/" + id)).contains("Switch Norte", "Tagged", "2001:db8::/48",
            "href=\"/ipam/vlans\">VLANs</a>", "<span aria-current=\"page\">VLAN 238</span>",
            "id=\"ipam-linked-rows\"", "id=\"ipam-host\"");
        long membershipId = jdbc.queryForObject("SELECT id FROM ipam_vlan_interface WHERE vlan_id=?", Long.class, id);
        write(path + "/interfaces", membership.replace("\"TAGGED\"", "\"UNTAGGED\"").replace("{", "{\"id\":" + membershipId + ","), 204);
        assertThat(page("/ipam/vlans/" + id)).contains("Untagged");
        mvc.perform(delete(path + "/interfaces/" + membershipId).with(csrf())).andExpect(status().isNoContent());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void rendersNearestParentsAndCountsOnlyDirectChildrenInAllocation() throws Exception {
        for (String cidr : List.of("10.0.0.0/8", "10.20.0.0/16", "10.20.1.0/24", "10.20.2.0/24", "2001:db8::/32", "2001:db8:1::/48")) {
            write("/api/ipam/prefixes", """
                {"cidr":"%s","name":"Rede","purpose":"MANAGEMENT","status":"ACTIVE"}
                """.formatted(cidr), 204);
        }
        long middle = jdbc.queryForObject("SELECT id FROM ipam_prefix WHERE cidr='10.20.0.0/16'", Long.class);
        long root = jdbc.queryForObject("SELECT id FROM ipam_prefix WHERE cidr='10.0.0.0/8'", Long.class);
        long leaf = jdbc.queryForObject("SELECT id FROM ipam_prefix WHERE cidr='10.20.1.0/24'", Long.class);
        write("/api/ipam/prefixes/" + leaf + "/addresses", """
            {"address":"10.20.1.1/24","state":"USED"}
            """, 204);
        write("/api/ipam/prefixes/" + leaf + "/addresses", """
            {"address":"10.20.1.2/24","state":"RESERVED"}
            """, 204);
        String detailPath = "/ipam/redes/" + root;
        assertThat(page("/ipam/redes/" + leaf)).contains("id=\"ipam-manual-open\"", "id=\"ipam-manual-dialog\"",
            "name=\"prefixId\" value=\"" + leaf + "\"", "/ipam-address-dialog.js");
        mvc.perform(post("/api/ipam/manual-interface-addresses").with(csrf())
                .param("prefixId", Long.toString(leaf)).param("cidr", "192.0.2.1/24")
                .param("hostId", "321").param("interfaceName", "ether1"))
            .andExpect(status().isBadRequest())
            .andExpect(content().string("Informe um endereço IP dentro do prefixo selecionado."));

        assertThat(page("/ipam/redes"))
            .contains("data-parent=\"" + middle + "\"", "0,79%", "Container", "Subprefixos", "IPs utilizáveis", "Utilização", "href=\"" + detailPath + "\"")
            .contains("Descrição</th>", "Em uso</span>", "aria-sort=\"ascending\"")
            .doesNotContain("id=\"ipam-summary\"", "ipam-prefix-menu-trigger");
        assertThat(page(detailPath))
            .contains("Detalhes do prefixo", "0,39% em subprefixos", "0,78%", "Subprefixos", "IP Addresses", "data-ipam-edit=\"prefix\"", "Add IP Address", "Add Prefixo", "data-ipam-delete-prefix",
                "href=\"/ipam/redes/" + middle + "\"", "10.20.1.0/24", "ipam-tree-toggle",
                "id=\"ipam-prefix-pagination\"", "Alocação em subprefixos", "Endereços IP utilizados ou reservados")
            .doesNotContain("2001:db8:1::/48", ">Nome</th>", "ipam-prefix-menu-trigger", "aria-label=\"Ações\"");
        assertThat(page("/ipam/redes/" + leaf))
            .contains("Detalhes do prefixo", "Em uso")
            .doesNotContain("class=\"system-breadcrumb\"", "class=\"ipam-prefix-badge ipam-prefix-status-ACTIVE\"");
        assertThat(page(detailPath + "?aba=ips"))
            .contains("IP Address</th>", "Status</th>", "Host</th>", "Interface</th>", "Descrição</th>", "id=\"ipam-address-rows\"", "IPs disponíveis")
            .doesNotContain("id=\"ipam-tree-rows\"", "class=\"system-breadcrumb\"");
        mvc.perform(get("/ipam/redes/0")).andExpect(status().isNotFound());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void rendersOnlyOneClosedEditorAndNoUnrelatedTableFragments() throws Exception {
        String html = page("/ipam/redes");
        assertThat(html.split("id=\"ipam-form\"", -1)).hasSize(2);
        assertThat(html.split("id=\"ipam-tree-rows\"", -1)).hasSize(2);
        assertThat(html).containsPattern("(?s)<dialog[^>]*id=\"ipam-dialog\"[^>]*>.*id=\"ipam-form\".*?</dialog>")
            .doesNotContainPattern("<dialog[^>]*\\sopen(?:\\s|=|>)")
            .doesNotContain("Domínio L2</th>", "Observação</th>", "Gateway</th>");
    }

    @Test
    @WithMockUser
    void hidesIpamAndRejectsDirectAccessForRegularUsers() throws Exception {
        assertThat(page("/disponibilidade")).doesNotContain("data-sidebar-group=\"ipam\"");
        for (String path : List.of("/ipam", "/ipam/redes", "/ipam/redes/1", "/ipam/vlans", "/ipam/vlans/1",
                "/ipam/interfaces", "/ipam/ipaddresses", "/ipam/ipaddresses/rows", "/api/ipam/interfaces/321", "/api/ipam/prefixes/parent")) {
            mvc.perform(get(path)).andExpect(status().isForbidden());
        }
        write("/api/ipam/prefixes", "{}", 403);
        mvc.perform(delete("/api/ipam/vlans/1").with(csrf())).andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void savesPrefixEditorFieldsAndResolvesTheNearestParent() throws Exception {
        write("/api/ipam/prefixes", """
            {"cidr":"10.20.0.0/16","status":"ACTIVE"}
            """, 204);
        write("/api/ipam/prefixes", """
            {"cidr":"10.20.1.0/24","status":"ACTIVE","purpose":"Enlaces",
             "allUsable":true,"fullyUtilized":true}
            """, 204);
        long id = jdbc.queryForObject("SELECT id FROM ipam_prefix WHERE cidr='10.20.1.0/24'", Long.class);
        mvc.perform(get("/api/ipam/prefixes/parent").param("cidr", "10.20.1.0/25"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.cidr").value("10.20.1.0/24"));
        mvc.perform(get("/api/ipam/prefixes/parent").param("cidr", "10.20.1.0/25").param("id", Long.toString(id)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.cidr").value("10.20.0.0/16"));

        String path = "/ipam/redes/" + id;
        assertThat(page(path)).contains("Enlaces", "256", "100% de ocupação integral", "data-all-usable=\"true\"", "data-fully-utilized=\"true\"")
            .doesNotContain("name=\"gateway\"", "name=\"name\"", "name=\"allUsable\"", "name=\"fullyUtilized\"");
        write("/api/ipam/prefixes", """
            {"id":%d,"cidr":"10.20.1.0/24","status":"ACTIVE","purpose":"Enlaces","description":"Editado"}
            """.formatted(id), 204);
        assertThat(page(path)).contains("Editado", "data-all-usable=\"true\"", "data-fully-utilized=\"true\"");
        write("/api/ipam/prefixes", """
            {"id":%d,"cidr":"10.20.1.0/24","status":"ACTIVE","purpose":"Enlaces",
             "allUsable":false,"fullyUtilized":false}
            """.formatted(id), 204);
        assertThat(page(path)).contains("254", "data-all-usable=\"false\"", "data-fully-utilized=\"false\"");
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void blocksPrefixDeletionWhileDependenciesExist() throws Exception {
        createPrefix("10.20.0.0/16");
        createPrefix("10.20.1.0/24");
        String parent = "/api/ipam/prefixes/" + prefixId("10.20.0.0/16");
        String child = "/api/ipam/prefixes/" + prefixId("10.20.1.0/24");
        mvc.perform(delete(parent).with(csrf())).andExpect(status().isConflict());
        write(child + "/addresses", """
            {"address":"10.20.1.5","state":"USED"}
            """, 204);
        mvc.perform(delete(child).with(csrf())).andExpect(status().isConflict());

        createPrefix("192.0.2.0/24");
        String empty = "/api/ipam/prefixes/" + prefixId("192.0.2.0/24");
        mvc.perform(delete(empty).with(csrf())).andExpect(status().isNoContent());
        createPrefix("198.51.0.0/16");
        createPrefix("198.51.100.0/24");
        write("/api/ipam/prefixes/bulk-delete",
            "[%d,%d]".formatted(prefixId("198.51.0.0/16"), prefixId("198.51.100.0/24")), 204);
        assertThat(page("/ipam/redes")).contains("data-ipam-bulk-all", "10.20.0.0/16")
            .doesNotContain("198.51.0.0/16", "198.51.100.0/24");
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void derivesAddressesOnlyFromDiscoveryAndPreservesReservations() throws Exception {
        createPrefix("10.20.1.0/24");
        long id = prefixId("10.20.1.0/24");
        String path = "/ipam/redes/" + id + "?aba=ips";
        String api = "/api/ipam/prefixes/" + id + "/addresses";
        var host = new ManagedHost("800", "rt-pop", "RT POP", List.of(), List.of(), "42", "10.20.1.1",
            "", true, "161", 2, "", false, null, true, 0, 0, "", "");
        hosts.put(host);
        hosts.raw(host.id(), new com.fasterxml.jackson.databind.ObjectMapper().readTree("""
            {"interfaces":[{"interfaceid":"42","ip":"10.20.1.1"},{"interfaceid":"43","ip":"10.20.1.11"}]}
            """));
        jdbc.update("""
            INSERT INTO ipam_discovered_address (host_id, interface_name, address, prefix_length)
            VALUES ('800', 'bridge', '10.20.1.1', 24), ('800', 'vlan238', '10.20.1.10', 24)
            """);
        write(api, """
            {"address":"10.20.1.5/24","state":"RESERVED","first":"10.20.1.2","last":"10.20.1.9","description":"Enlace"}
            """, 204);
        assertThat(page(path)).contains("RT POP", "10.20.1.1/24", "10.20.1.10/24", "10.20.1.5/24", "bridge", "vlan238",
            "10.20.1.2 – 10.20.1.4", "10.20.1.6 – 10.20.1.9", "Enlace",
            "data-ipam-host-link=\"800\"", "data-ipam-host-address=\"10.20.1.1\"",
            "href=\"/incidentes?hostId=800\"", "id=\"host-dialog\"",
            "10.20.1.11 – 10.20.1.254 · Sem ocupação conhecida no IPAM")
            .doesNotContain("data-ipam-host-address=\"10.20.1.10\"");
        String reservedList = page(path + "&status=RESERVED&modo=individual");
        assertThat(reservedList).contains("data-total=\"1\"", "10.20.1.5/24").doesNotContain("10.20.1.10/24");
        write(api, """
            {"address":"10.20.1.20","state":"USED","first":"10.20.1.2","last":"10.20.1.9"}
            """, 400);
        write(api, """
            {"address":"10.20.1.255","state":"USED"}
            """, 400);
        write(api, """
            {"address":"10.20.1.1","state":"RESERVED"}
            """, 409);
        write(api, """
            {"address":"10.20.1.1","original":"10.20.1.1","state":"USED","hostId":"800","locked":true,"description":"Roteador"}
            """, 204);
        write(api, """
            {"address":"10.20.1.8","original":"10.20.1.10","state":"USED","hostId":"800","locked":true}
            """, 409);
        hosts.put(new ManagedHost("801", "sw-pop", "SW POP", List.of(), List.of(), "", "10.20.1.5",
            "", true, "161", 2, "", true, null, true, 0, 0, "", ""));
        assertThat(page(path + "&status=CONFLICT")).doesNotContain("10.20.1.5/24");
        jdbc.update("""
            INSERT INTO ipam_discovered_address (host_id, interface_name, address, prefix_length)
            VALUES ('801', 'ether1', '10.20.1.5', 24)
            """);
        assertThat(page(path + "&status=CONFLICT")).contains("10.20.1.5/24", "SW POP", "Enlace");
        assertThat(jdbc.queryForObject("SELECT status FROM ipam_address WHERE address='10.20.1.5'", String.class))
            .isEqualTo("RESERVED");
        long record = jdbc.queryForObject("SELECT id FROM ipam_address WHERE address='10.20.1.5'", Long.class);
        write(api, """
            {"id":%d,"original":"10.20.1.5","address":"10.20.1.7","state":"RESERVED"}
            """.formatted(record), 204);
        mvc.perform(delete(api + "/" + record).with(csrf())).andExpect(status().isNoContent());
        assertThat(page(path)).contains("10.20.1.5/24", "SW POP", "Roteador").doesNotContain("10.20.1.7/24");
        org.mockito.Mockito.verifyNoInteractions(interfaces);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void paginatesLargeNetworksAndUsesTheMostSpecificSubnetBoundaries() throws Exception {
        createPrefix("10.0.0.0/8");
        createPrefix("10.0.0.0/24");
        createPrefix("10.0.1.0/31");
        createPrefix("2001:db8::/32");
        String root = "/ipam/redes/" + prefixId("10.0.0.0/8") + "?aba=ips";
        assertThat(page(root)).contains("10.0.0.1 – 10.0.0.254", "10.0.1.0 – 10.0.1.1");
        assertThat(page(root + "&modo=individual&pagina=335545"))
            .contains("10.255.255.254/8", "data-page=\"335545\"");
        String ipv6 = "/ipam/redes/" + prefixId("2001:db8::/32") + "?aba=ips&modo=individual";
        assertThat(page(ipv6 + "&pagina=999999999999999999999999999999"))
            .contains("2001:db8:ffff:ffff:ffff:ffff:ffff:ffff/32", "data-total=\"79228162514264337593543950336\"");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ipam_address", Integer.class)).isZero();
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void sortsAddressSpansBeforePagination() throws Exception {
        createPrefix("10.20.0.0/16");
        long id = prefixId("10.20.0.0/16");
        String path = "/ipam/redes/" + id + "?aba=ips";
        String api = "/api/ipam/prefixes/" + id + "/addresses";
        write(api, """
            {"address":"10.20.0.2","state":"USED"}
            """, 204);
        write(api, """
            {"address":"10.20.0.10","state":"RESERVED"}
            """, 204);

        assertThat(page(path)).contains("data-total=\"5\"", ">10.20.0.1</small>", "class=\"ipam-state-USED\">Em uso</span>")
            .doesNotContain("10.20.0.1 – 10.20.0.1");
        assertThat(page(path + "&modo=individual&decrescente=true&pagina=2"))
            .contains("aria-sort=\"descending\"", "data-page=\"2\"", "10.20.255.204/16")
            .doesNotContain("10.20.255.205/16");
        assertThat(page(path + "&modo=individual&coluna=1&decrescente=true"))
            .containsPattern("(?s)>10\\.20\\.0\\.10/16</button>.*?>10\\.20\\.0\\.2/16</button>")
            .contains("data-total=\"65534\"");
        assertThat(page(path + "&modo=individual&status=RESERVED&pagina=2"))
            .contains("data-page=\"1\"", "data-total=\"1\"", ">10.20.0.10/16</button>")
            .doesNotContain(">10.20.0.2/16</button>");
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void appliesPoolHostAndFullyUtilizedPrefixRules() throws Exception {
        write("/api/ipam/prefixes", """
            {"cidr":"198.51.100.0/30","status":"ACTIVE","allUsable":true}
            """, 204);
        long pool = prefixId("198.51.100.0/30");
        write("/api/ipam/prefixes/" + pool + "/addresses", """
            {"address":"198.51.100.0","state":"RESERVED"}
            """, 204);
        assertThat(page("/ipam/redes/" + pool + "?aba=ips")).contains("198.51.100.0/30")
            .doesNotContain("25,00%");

        createPrefix("198.51.100.4/32");
        long single = prefixId("198.51.100.4/32");
        assertThat(page("/ipam/redes/" + single + "?aba=ips"))
            .contains("1 IP disponível", "data-address=\"198.51.100.4/32\"");

        write("/api/ipam/prefixes", """
            {"cidr":"198.51.100.8/31","status":"ACTIVE","fullyUtilized":true}
            """, 204);
        long full = prefixId("198.51.100.8/31");
        assertThat(page("/ipam/redes/" + full + "?aba=ips&modo=individual"))
            .contains("198.51.100.8/31", "198.51.100.9/31")
            .doesNotContain("100,00%");
        write("/api/ipam/prefixes/" + full + "/addresses", """
            {"address":"198.51.100.8","state":"RESERVED"}
            """, 409);
    }

    private void createPrefix(String cidr) throws Exception {
        write("/api/ipam/prefixes", """
            {"cidr":"%s","status":"ACTIVE"}
            """.formatted(cidr), 204);
    }

    private long prefixId(String cidr) {
        return jdbc.queryForObject("SELECT id FROM ipam_prefix WHERE cidr=?", Long.class, cidr);
    }

    private String page(String path) throws Exception {
        return mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    }

    private void write(String path, String json, int responseStatus) throws Exception {
        mvc.perform(post(path).with(csrf()).contentType("application/json").content(json))
            .andExpect(status().is(responseStatus));
    }
}
