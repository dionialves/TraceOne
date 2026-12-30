package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;
import br.com.scriptping.zabbix.ZabbixService;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:aggregation-services;DB_CLOSE_DELAY=-1",
    "spring.datasource.username=sa", "spring.datasource.password=",
    "indicators.aggregation.initial-delay-ms=3600000", "zabbix.url=", "zabbix.username=", "zabbix.password="
})
@AutoConfigureMockMvc
@DirtiesContext
@WithMockUser(roles="ADMIN")
class AggregationServicesTests {
    @Autowired MockMvc mvc;
    @Autowired AvailabilitySettings settings;
    @Autowired MinuteAggregationScheduled aggregation;
    @Autowired AggregationExecutionStore executions;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean ZabbixService monitor;

    @Test
    void exposesServicePersistsCycleAndDisablesFutureProcessing() throws Exception {
        mvc.perform(get("/configuracao/servicos")).andExpect(status().isOk()).andExpect(view().name("services"))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("Agregação de dados")))
            .andExpect(content().string(org.hamcrest.Matchers.containsString("href=\"/configuracao/servicos/agregacao\"")))
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("aggregation-service-dialog"))));
        String detail = mvc.perform(get("/configuracao/servicos/agregacao"))
            .andExpect(status().isOk()).andExpect(view().name("aggregation-service"))
            .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(detail).contains("id=\"aggregation-service-form\"", "id=\"service-history-rows\"", "id=\"cycle-status\"")
            .doesNotContain("aggregation-service-dialog");
        assertThat(detail).contains("id=\"aggregation-execution-dialog\"", "standard-modal",
            "id=\"service-execution-dismiss\"", "id=\"service-execution-close\"");
        assertThat(detail).contains("data-cycle=\"cycle1Rows\"", "data-cycle=\"cycle2Interval\"",
            "data-cycle=\"cycle5Window\"", "data-cycle=\"cyclePool\"");
        assertThat(detail.indexOf("id=\"aggregation-service-form\"")).isLessThan(detail.indexOf("id=\"service-history-rows\""));
        assertThat(detail.indexOf("id=\"service-history-rows\"")).isLessThan(detail.indexOf("id=\"aggregation-execution-dialog\""));
        assertThat(detail.indexOf("id=\"aggregation-execution-dialog\"")).isLessThan(detail.indexOf("id=\"cycle-status\""));
        assertThat(detail.indexOf("id=\"cycle-status\"")).isLessThan(detail.indexOf("id=\"service-stage-rows\""));
        jdbc.update("INSERT INTO ping_sample(host_id,target,measured_at,latency,latency_limit) VALUES(?,?,?,?,?)",
            "service-test", "127.0.0.1", System.currentTimeMillis()-60000, 5d, 20d);
        jdbc.update("INSERT INTO ping_sample(host_id,target,measured_at,latency,latency_limit) VALUES(?,?,?,?,?)",
            "service-history-test", "127.0.0.2", System.currentTimeMillis()-16L*86400000, 5d, 20d);
        aggregation.aggregate();
        var latest = executions.latest();
        assertThat(latest.status()).isEqualTo("COMPLETED");
        assertThat(latest.rawPings()).isEqualTo(2);
        assertThat(latest.minuteSummaries()).isEqualTo(2);
        assertThat(latest.finishedAt()).isNotNull();
        mvc.perform(get("/configuracao/servicos/agregacao/api")).andExpect(status().isOk())
            .andExpect(jsonPath("$.latest.status").value("COMPLETED"))
            .andExpect(jsonPath("$.history[0].rawPings").value(2))
            .andExpect(jsonPath("$.stages.length()").value(1))
            .andExpect(jsonPath("$.stages[0].sourceMinutes").value(0))
            .andExpect(jsonPath("$.stages[0].destinationMinutes").value(1))
            .andExpect(jsonPath("$.stages[0].sourceRows").value(2))
            .andExpect(jsonPath("$.stages[0].destinationRows").value(2))
            .andExpect(jsonPath("$.stages[0].status").value("COMPLETED"))
            .andExpect(jsonPath("$.schedule.length()").value(3))
            .andExpect(jsonPath("$.latest.destinationMinutes").value(1));
        aggregation.run(AggregationCycle.of(settings.current(),2),()->null);
        var history=executions.latest();
        assertThat(history.destinationMinutes()).isEqualTo(2);
        assertThat(history.sourceRows()).isOne();
        assertThat(history.historyRows()).isOne();
        assertThat(executions.stages(history.id())).singleElement().satisfies(stage->{
            assertThat(stage.sourceMinutes()).isOne();
            assertThat(stage.destinationMinutes()).isEqualTo(2);
            assertThat(stage.status()).isEqualTo("COMPLETED");
        });

        long revision = settings.state().revision();
        String update = """
            {"revision":%d,"enabled":false,"intervalMs":30000,"batchSize":2000,"initialDelayMs":0}
            """.formatted(revision);
        mvc.perform(post("/configuracao/servicos/agregacao/api").with(csrf()).contentType("application/json").content(update))
            .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(false))
            .andExpect(jsonPath("$.intervalMs").value(30000));
        assertThat(settings.current().flag("aggregationEnabled")).isFalse();
        int cycles = executions.count();
        jdbc.update("INSERT INTO ping_sample(host_id,target,measured_at,latency,latency_limit) VALUES(?,?,?,?,?)",
            "service-test", "127.0.0.1", System.currentTimeMillis()-60000, 5d, 20d);
        aggregation.aggregate();
        assertThat(executions.count()).isEqualTo(cycles);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_sample WHERE id>(SELECT raw_cursor_id FROM ping_aggregation_progress WHERE id=1)", Long.class))
            .isEqualTo(1);
        mvc.perform(post("/configuracao/servicos/agregacao/api").with(csrf()).contentType("application/json").content(update))
            .andExpect(status().isConflict());

        String resume = update.replace("\"revision\":" + revision, "\"revision\":" + settings.state().revision())
            .replace("\"enabled\":false", "\"enabled\":true");
        mvc.perform(post("/configuracao/servicos/agregacao/api").with(csrf()).contentType("application/json").content(resume))
            .andExpect(status().isOk()).andExpect(jsonPath("$.enabled").value(true));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            var resumed = executions.latestFor(1);
            if (resumed.id() > latest.id() && resumed.status().equals("COMPLETED")) break;
            Thread.sleep(25);
        }
        assertThat(executions.latestFor(1).id()).isGreaterThan(latest.id());
        assertThat(executions.latestFor(1).status()).isEqualTo("COMPLETED");
        assertThat(executions.latestFor(1).rawPings()).isEqualTo(1);
        mvc.perform(get("/configuracao/servicos/agregacao/api").param("executionId", String.valueOf(latest.id())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.stageExecution.id").value(latest.id()))
            .andExpect(jsonPath("$.stages[0].sourceRows").value(2));
    }

    @Test
    @org.springframework.transaction.annotation.Transactional
    void stageStatusAndRetentionFollowTheParentCycle() {
        long id = executions.start(System.currentTimeMillis());
        assertThat(executions.stages(id)).hasSize(3);
        assertThat(executions.stages(id).getLast().destinationMinutes()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregation_execution_stage WHERE execution_id=? AND source_minutes>=5",Long.class,id)).isZero();
        // Legacy statistics remain in the database, but retired promotion is not an active aggregation stage.
        jdbc.update("INSERT INTO ping_aggregation_execution_stage(execution_id,source_minutes,status) VALUES(?,5,'WAITING')",id);
        assertThat(executions.stages(id)).hasSize(3);
        assertThat(executions.stages(id).getFirst().status()).isEqualTo("RUNNING");
        assertThat(executions.stages(id).get(1).status()).isEqualTo("WAITING");
        executions.raw(id, new MinuteAggregationService.Batch(1, 1, 1, 1));
        executions.finishStage(id, 0, "COMPLETED");
        executions.phase(id, 1);
        executions.history(id, 1, new MinuteAggregationService.Promotion(1,true,2,5));
        executions.finishStage(id, 1, "DEFERRED");
        executions.phase(id, 2);
        executions.finish(id, "FAILED", "Example");
        var stages = executions.stages(id);
        assertThat(stages.get(0).status()).isEqualTo("COMPLETED");
        assertThat(stages.get(1).status()).isEqualTo("DEFERRED");
        assertThat(stages.get(1).sourceRows()).isEqualTo(5);
        assertThat(stages.get(1).destinationRows()).isEqualTo(2);
        assertThat(stages.get(2).status()).isEqualTo("FAILED");
        assertThat(stages).hasSize(3);
        jdbc.update("DELETE FROM ping_aggregation_execution WHERE id=?", id);
        assertThat(executions.stages(id)).isEmpty();
    }

    @Test
    @WithMockUser(roles="USER")
    void normalUsersCannotAccessOrChangeServices() throws Exception {
        mvc.perform(get("/configuracao/servicos")).andExpect(status().isForbidden());
        mvc.perform(get("/configuracao/servicos/agregacao")).andExpect(status().isForbidden());
        mvc.perform(get("/configuracao/servicos/agregacao/api")).andExpect(status().isForbidden());
        mvc.perform(post("/configuracao/servicos/agregacao/api").with(csrf())).andExpect(status().isForbidden());
    }

    @Test
    void stopsAfterCommittedBatchWhenDisabledDuringExecution() {
        var config = mock(AvailabilitySettings.class);
        var store = mock(AggregationExecutionStore.class);
        var summaries = mock(MinuteAggregationService.class);
        var running = new HashMap<>(AvailabilitySettings.seed().values());
        var stopped = new HashMap<>(running);
        stopped.put("aggregationEnabled", 0d);
        when(config.current()).thenReturn(new AvailabilitySettings.Values(running));
        when(config.number("batch")).thenReturn(10);
        when(store.begin(anyLong(),any(),anyInt())).thenReturn(42L);
        when(summaries.capture(any(),anyLong())).thenReturn(new MinuteAggregationService.RawTarget(20,1));
        var batch = new MinuteAggregationService.Batch(10,20,10,1);
        when(summaries.rawBatch(any(),any(),anyInt())).thenAnswer(invocation -> {
            when(config.current()).thenReturn(new AvailabilitySettings.Values(stopped));
            return batch;
        });
        var worker = new MinuteAggregationScheduled(summaries,10);
        ReflectionTestUtils.setField(worker,"settings",config);
        ReflectionTestUtils.setField(worker,"executions",store);
        worker.aggregate();
        verify(summaries,times(1)).rawBatch(any(),any(),anyInt());
        verify(store).raw(42,batch);
        verify(store).finish(42,"STOPPED",null);
        verify(summaries,never()).promoteBatch(any(),anyLong(),any(),anyInt());
    }
}
