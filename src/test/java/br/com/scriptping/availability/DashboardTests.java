package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;

import br.com.scriptping.zabbix.ZabbixService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import org.junit.jupiter.api.Test;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import br.com.scriptping.aggregation.MinuteAggregationScheduled;

@SpringBootTest(
    properties = {
        "indicators.aggregation.initial-delay-ms=3600000",
        "indicators.availability.initial-delay-ms=3600000",
        "spring.datasource.url=jdbc:h2:mem:test;DB_CLOSE_DELAY=-1",
        "zabbix.url=",
        "zabbix.username=",
        "zabbix.password=",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "monitor.loss.minimum-coverage-ratio=0",
        "monitor.loss.minimum-samples=1",
    }
)
@AutoConfigureMockMvc
@org.springframework.security.test.context.support.WithMockUser(roles = "ADMIN")
class DashboardTests {

    @Autowired AvailabilitySettings settings;

    @Test
    void adminCanSaveAndRecoverThePreviousLimits() throws Exception {
        var request=post("/configuracao/disponibilidade")
            .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf())
            .param("revision",Long.toString(settings.state().revision()));
        settings.current().values().forEach((k,v) -> request.param(k,k.equals("critical") ? "25" : v.toString()));
        mvc.perform(request).andExpect(status().is3xxRedirection());
        assertThat(settings.current().number("critical")).isEqualTo(25);
        mvc.perform(get("/configuracao/disponibilidade").param("restore","1"))
            .andExpect(status().isOk()).andExpect(model().attributeExists("versions","restore"));
    }

    @Test
    @org.springframework.security.test.context.support.WithMockUser(roles="USER")
    void settingsRequireAdmin() throws Exception {
        mvc.perform(get("/configuracao/disponibilidade")).andExpect(status().isForbidden());
        mvc.perform(post("/configuracao/disponibilidade")
            .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()))
            .andExpect(status().isForbidden());
    }

    @Test
    void settingsRenderOneStickySaveForAllFiveSections() throws Exception {
        var html=mvc.perform(get("/configuracao/disponibilidade")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(html).contains("Coleta ICMP","Classificação","Indicadores","Retenção de dados","Avançado",
            "name=\"critical\"","name=\"_csrf\"").doesNotContain("role=\"tablist\"");
        assertThat(settings.current().values()).hasSize(40);
        settings.current().values().keySet().forEach(key ->
            assertThat(html).as(key).containsOnlyOnce("name=\"" + key + "\""));
        assertThat(html.split("role=\"tooltip\"", -1)).hasSize(41);
        assertThat(html).contains("icons.svg#help", "Essa consulta não envia um novo ping.");
        assertThat(html).containsOnlyOnce("<footer class=\"zabbix-actions\">")
            .containsOnlyOnce("</svg>Salvar")
            .contains("Cancelar alterações", "name=\"revision\"", "id=\"availability-config\"");
        assertThat(html).contains("Agregação e publicação",
            "Saúde e validade das leituras", "Atualização da página e do mapa", "Consultas e histórico",
            "Armazenamento", "Limpeza", "Atenção ≥", "Normal ≤", "Normal ≥", "/availability-settings.js");
    }

    @Test
    void mapPeriodOptionsAreRenderedWithTwentyFourHoursSelected() throws Exception {
        var html = mvc.perform(get("/mapas")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var select = java.util.regex.Pattern.compile("<select id=\"map-period\">(.*?)</select>", java.util.regex.Pattern.DOTALL)
            .matcher(html);
        assertThat(select.find()).isTrue();
        String options = select.group(1);
        assertThat(java.util.regex.Pattern.compile("<option ").matcher(options).results().count())
            .isEqualTo(AvailabilityPeriod.OPTIONS.size());
        assertThat(options).contains("value=\"1440\" selected=\"selected\"", "Última 1 hora", "Último 1 dia");
    }

    @Test
    void mapEditorUsesDefaultSelectionWithoutSeparateToolButtons() throws Exception {
        var html = mvc.perform(get("/mapas")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(html).contains("id=\"connect\"", "id=\"delete-item\"")
            .doesNotContain("id=\"select-tool\"", "id=\"pan-tool\"");
    }

    @Test
    void rendersDiagnosticsAndSharedAvailabilityComponents() throws Exception {
        mvc.perform(get("/diagnostico/grupos")).andExpect(status().isOk())
            .andExpect(view().name("diagnostics"))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("diagnostic-groups")));
        mvc.perform(get("/diagnostico/grupos/pop")).andExpect(status().isOk())
            .andExpect(view().name("diagnostics"))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("diagnostic-groups-table")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("data-group-sort=\"operational\"")));
        mvc.perform(get("/disponibilidade")).andExpect(status().isOk())
            .andExpect(content().string(org.hamcrest.Matchers.containsString("operational-details")));
    }


    @Test
    @org.springframework.transaction.annotation.Transactional
    void savesAndReopensTopologyAndRejectsStaleEdits() throws Exception {
        mvc.perform(get("/mapas")).andExpect(status().isOk()).andExpect(view().name("maps"));
        String draft = """
            {"layout":{"name":"Backbone","nodes":[{"groupId":"a","name":"A","x":40,"y":80},
            {"groupId":"b","name":"B","x":60,"y":90}],"links":[{"from":"a","to":"b"}]}}
            """;
        String saved = mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json").content(draft))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(1))
            .andExpect(jsonPath("$.layout.publication").doesNotExist())
            .andExpect(jsonPath("$.updatedAt").isNumber())
            .andExpect(jsonPath("$.layout.width").doesNotExist())
            .andExpect(jsonPath("$.layout.height").doesNotExist())
            .andExpect(jsonPath("$.layout.nodes[0].id").value("a"))
            .andReturn().getResponse().getContentAsString();
        mvc.perform(get("/api/maps")).andExpect(jsonPath("$[0].layout.links[0].to").value("b"));
        mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json").content(saved.replace("Backbone", "Backbone atualizado")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.revision").value(2));
        mvc.perform(get("/api/maps")).andExpect(jsonPath("$[0].layout.name").value("Backbone atualizado"));
        mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json").content(saved.replace("Backbone", "")))
            .andExpect(status().isBadRequest());
        mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json").content(saved))
            .andExpect(status().isConflict());
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void savesCameraAndElementsBeyondLegacyCanvasBounds() throws Exception {
        String draft = """
            {"layout":{"name":"Rede","width":2400,"height":1000,"camera":{"x":-900,"y":300,"scale":0.4},
            "nodes":[{"id":"one","name":"Centro","x":-1900,"y":3840},
                     {"id":"two","groupId":"a","name":"POP","x":1500,"y":720},
                     {"id":"three","hostId":"router","labelPosition":"RIGHT","name":"Host","x":300,"y":80}],
            "links":[{"from":"one","to":"two"}]}}
            """;
        mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json").content(draft))
            .andExpect(status().isOk()).andExpect(jsonPath("$.layout.nodes[0].x").value(-1900))
            .andExpect(jsonPath("$.layout.links[0].from").value("one"));
        mvc.perform(get("/api/maps")).andExpect(jsonPath("$[0].layout.nodes[2].hostId").value("router"))
            .andExpect(jsonPath("$[0].layout.camera.scale").value(0.4))
            .andExpect(jsonPath("$[0].layout.nodes[2].labelPosition").value("RIGHT"))
            .andExpect(jsonPath("$[0].layout.nodes[0].labelPosition").value("BELOW"));
        mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json").content(draft.replace("0.4", "0")))
            .andExpect(status().isBadRequest());
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void savesMinimumMapSeverityAndRejectsInvalidValues() throws Exception {
        String draft = """
            {"layout":{"name":"Filtro","minimumSeverity":2,"nodes":[],"links":[]}}
            """;
        mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json").content(draft))
            .andExpect(status().isOk()).andExpect(jsonPath("$.layout.minimumSeverity").value(2));
        mvc.perform(get("/api/maps"))
            .andExpect(jsonPath("$[0].layout.minimumSeverity").value(2));
        for (String value : java.util.List.of("-1", "6")) {
            mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json")
                .content(draft.replace("\"minimumSeverity\":2", "\"minimumSeverity\":" + value)))
                .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/maps").with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf()).contentType("application/json")
            .content(draft.replace("\"minimumSeverity\":2,", "")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.layout.minimumSeverity").value(0));
    }

    @Test
    void availabilityRouteIsAccessible() throws Exception {
        String html = mvc.perform(get("/disponibilidade")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var matcher = java.util.regex.Pattern.compile("<select id=\"period\"[^>]*>(.*?)</select>",
            java.util.regex.Pattern.DOTALL).matcher(html);
        assertThat(matcher.find()).isTrue();
        String options = matcher.group(1);
        assertThat(java.util.regex.Pattern.compile("<option\\s").matcher(options).results().count()).isEqualTo(15);
        assertThat(options).contains("value=\"1051200\">Últimos 2 anos</option>");
        assertThat(options).contains("value=\"2880\" selected=\"selected\"");
        assertThat(html).contains("data-group-table=\"true\"", "id=\"incident-group-picker\"")
            .doesNotContain("id=\"host-search\"", "data-sort=\"groups\"");

        String groupHtml = mvc.perform(get("/disponibilidade").param("groupId", "pop"))
            .andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(groupHtml).contains("data-group-table=\"false\"", "id=\"host-search\"", "data-sort=\"groups\"")
            .doesNotContain("id=\"incident-group-picker\"");

        String hostHtml = mvc.perform(get("/disponibilidade").param("hostId", "123"))
            .andExpect(status().isOk()).andReturn().getResponse()
            .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(hostHtml).contains("id=\"technical\"", "id=\"availability-chart\"", "id=\"latency-chart\"")
            .doesNotContain("id=\"availability-hosts\"", "id=\"availability-pagination\"", "id=\"host-search\"");
    }

    @Test
    void removedPagesAreNotAccessibleAndHomeOpensAvailability() throws Exception {
        mvc.perform(get("/configuracao/hosts")).andExpect(status().isOk());
        mvc.perform(get("/")).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/disponibilidade"));
        for (String path : java.util.List.of("/hosts", "/grupos", "/hosts/details", "/dashboard")) {
            mvc.perform(get(path)).andExpect(status().isNotFound());
            mvc.perform(get(path).header("HX-Request", "true")).andExpect(status().isNotFound());
        }
    }

    @Autowired
    AvailabilityDashboard availabilityDashboard;

    @Test
    void availabilityFiltersGroupsAndReadsMinuteSummaries() throws Exception {
        var first = new Host("av-a", "Host A", "127.0.0.1", java.util.List.of(new Host.Group("av-g", "Grupo A")));
        var second = new Host("av-b", "Host B", "127.0.0.2", java.util.List.of());
        org.mockito.Mockito.when(monitor.hosts()).thenReturn(java.util.List.of(first, second));
        insertSample(first, 10d, null);
        insertSample(second, null, "Tempo esgotado");
        aggregation.aggregate();
        cache.refresh();
        for (int minutes : AvailabilityDashboard.MINUTES) {
            mvc.perform(get("/api/availability").param("minutes", String.valueOf(minutes)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.view.hosts.length()").value(2))
                .andExpect(jsonPath("$.view.report.total.technical").value(50));
            mvc.perform(get("/api/availability").param("minutes", String.valueOf(minutes)).param("groupId", "av-g"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.view.hosts.length()").value(1))
                .andExpect(jsonPath("$.view.report.total.technical").value(100));
        }
        mvc.perform(get("/api/availability/dashboard").param("minutes", "5").param("q", "av-a"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.view.hosts.length()").value(1))
            .andExpect(jsonPath("$.view.hosts[0].ip").value("127.0.0.1"))
            .andExpect(jsonPath("$.page.selectedTotal").value(2))
            .andExpect(jsonPath("$.view.report.total.technical").value(50));
        mvc.perform(get("/api/availability").param("minutes", "31")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/availability").param("groupId", "missing")).andExpect(status().isNotFound());
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    MinuteAggregationScheduled aggregation;

    @Autowired
    org.springframework.jdbc.core.JdbcTemplate jdbc;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    ZabbixService monitor;

    @Test
    void persistsFailuresWithoutTurningThemIntoZero() {
        Host h = new Host("test", "Teste", "127.0.0.1", java.util.List.of());
        insertSample(h, 10d, null);
        insertSample(h, null, "Tempo esgotado");
        aggregation.aggregate();
        cache.refresh();
        var result = availabilityDashboard.query(5, "");
        var summaries = jdbc.queryForMap("SELECT SUM(total_pings) AS total, SUM(lost) AS lost, SUM(latency_sum) AS latency FROM ping_minute WHERE host_id='test'");
        assertThat(((Number)summaries.get("total")).longValue()).isEqualTo(2);
        assertThat(((Number)summaries.get("lost")).longValue()).isEqualTo(1);
        assertThat(((Number)summaries.get("latency")).doubleValue()).isEqualTo(10d);
    }

    @Autowired
    AvailabilitySnapshotCache cache;

    @Autowired
    AvailabilitySnapshotRepository snapshots;

    @Test
    void failedSnapshotReplacementRollsBackDeletionAndRetainsPublishedVersion() {
        var h=new Host("rollback-host", "Rollback", "127.0.0.4", java.util.List.of());
        org.mockito.Mockito.when(monitor.hosts()).thenReturn(java.util.List.of(h));
        insertSample(h,10d,null);
        aggregation.aggregate();
        cache.refresh();
        var previous=snapshots.load();
        assertThat(previous).isNotNull();
        var invalid=new AvailabilitySnapshot(previous.format(), "invalid", -1, previous.to(),
            previous.load(), previous.hosts(), previous.periods());
        var payload=snapshots.encode(invalid);
        insertSample(h,null,"Tempo esgotado");
        aggregation.aggregate(); // New changes must survive a failed publication transaction.
        long changes=jdbc.queryForObject("SELECT COUNT(*) FROM availability_change",Long.class);
        long floor=jdbc.queryForObject("SELECT floor_revision FROM availability_change_state WHERE id=1",Long.class);
        jdbc.execute("ALTER TABLE availability_snapshot ADD CONSTRAINT snapshot_positive_time CHECK (built_at>=0)");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> snapshots.save(invalid,payload))
                .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(snapshots.load().version()).isEqualTo(previous.version());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM availability_change",Long.class)).isEqualTo(changes);
            assertThat(jdbc.queryForObject("SELECT floor_revision FROM availability_change_state WHERE id=1",Long.class)).isEqualTo(floor);
            assertThat(availabilityDashboard.query(5, "").view().hosts().getFirst().id()).isEqualTo(h.id());
        } finally {
            jdbc.execute("ALTER TABLE availability_snapshot DROP CONSTRAINT snapshot_positive_time");
        }
    }

    private void insertSample(Host host, Double latency, String error) {
        jdbc.update(
            "INSERT INTO ping_sample(host_id,target,measured_at,latency,error,latency_limit) VALUES(?,?,?,?,?,?)",
            host.id(), host.ip(), System.currentTimeMillis() - 60000, latency, error, 20d
        );
    }
}
