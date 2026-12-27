package br.com.scriptping.availability;

import br.com.scriptping.collector.proto.*;
import br.com.scriptping.ingestion.SampleIngestionService;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PolicyHistoryTests extends MinuteTestSupport {
    @Test void mixedWindowKeepsEachPolicyAfterCleanupAndRestart() {
        var settings=context.getBean(AvailabilitySettings.class);
        var next=new HashMap<>(settings.current().values());
        next.put("critical",25d);
        next.put("warning",23d);
        next.put("normalAvailability",95d);
        next.put("criticalAvailability",90d);
        next.put("criticalLoss",5d);
        var state=settings.save(1,next,"admin");
        assertThat(state.latest().start()%60000).isZero();
        assertThatThrownBy(() -> settings.save(1,next,"admin")).isInstanceOf(IllegalArgumentException.class);
        long change=System.currentTimeMillis()/60000*60000-120000;
        jdbc.update("UPDATE availability_policy_version SET valid_from=? WHERE revision=2",change);
        startAggregation();
        var rules=new PacketLossPolicy(context.getBean(AvailabilitySettings.class));
        var engine=new PacketLossAnalysisService(summaries,rules);
        var store=context.getBean(SampleIngestionService.class);
        var batch=Batch.newBuilder().setCollectorId("test").setBatchId(1);
        for (int i=0;i<2;i++) {
            batch.addResults(Result.newBuilder().setCollectorId("test").setHostId(host.id()).setTarget(host.ip())
                .setScheduledAt((change+(i==0 ? 1000 : -1000))*1000000).setAttemptId(i+1)
                .setStatus(Status.SUCCESS).setRttNs(22000000).setLatencyLimitMs(20));
        }
        store.saveBatch(batch.build());
        assertThat(jdbc.queryForList("SELECT policy_revision FROM ping_sample ORDER BY measured_at",Long.class))
            .containsExactly(1L,2L);
        summaries.aggregate(boundary(),100,change+60000);
        retention.cleanup();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_sample",Integer.class)).isZero();
        var hosts=List.of(host);
        var option=new AvailabilityPeriod(2,"",60,0);
        var before=engine.historical(hosts,change-60000,change,option);
        var after=engine.historical(hosts,change,change+60000,option);
        var mixed=engine.historical(hosts,change-60000,change+60000,option);
        assertThat(before.report().total().degraded()).isOne();
        assertThat(before.hosts().getFirst().status()).isEqualTo("CRITICO");
        assertThat(after.report().total().healthy()).isOne();
        assertThat(after.hosts().getFirst().status()).isEqualTo("NORMAL");
        assertThat(mixed.report().total().operational()).isEqualTo(50d);
        assertThat(mixed.report().total().rating().versions()).isEqualTo(2);
        assertThat(mixed.hosts().getFirst().status()).isEqualTo("CRITICO");
        assertThat(rules.at(change-1).loss(2d)).isEqualTo("CRITICO");
        assertThat(rules.at(change).loss(2d)).isEqualTo("ATENCAO");
        assertThat(rules.at(change-1).availability(96d)).isEqualTo("CRITICO");
        assertThat(rules.at(change).availability(96d)).isEqualTo("NORMAL");
        var snapshot=engine.buildAt(hosts,AvailabilityDashboard.MINUTES,change+60000);
        var updated=engine.buildAt(hosts,AvailabilityDashboard.MINUTES,change+60000);
        assertThat(updated.periods().get(60).hosts().get(host.id()).rating().versions()).isEqualTo(2);
    }

    @Test void invalidLimitsDoNotCreateAuditOrPolicy() {
        var settings=context.getBean(AvailabilitySettings.class);
        var values=new HashMap<>(settings.current().values());
        values.put("warning",30d);
        assertThatThrownBy(() -> settings.save(1,values,"admin")).isInstanceOf(IllegalArgumentException.class);
        assertThat(settings.state().revision()).isOne();
        values.put("warning",15d);
        values.put("pageSize",35d);
        assertThat(settings.save(1,values,"admin").history()).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM availability_settings_audit",Integer.class)).isEqualTo(2);
    }
}
