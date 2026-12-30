package br.com.scriptping.availability;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class IndicatorProjectionTests extends MinuteTestSupport {
    private final PacketLossPolicy policy = new PacketLossPolicy();

    @Test void upgradesExistingServiceWithoutLosingProgressOrResettingNewCounters() {
        insert(end-60000,12d,null);
        drain(100);
        step();
        var before=worker().state(false);
        jdbc.execute("DROP TABLE indicator_execution");
        jdbc.execute("ALTER TABLE indicator_service DROP COLUMN live_revision");
        jdbc.execute("ALTER TABLE indicator_service DROP COLUMN batch_id");
        var schema=new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(ds);
        var upgraded=worker().state(false);
        assertThat(upgraded.loadedFrom()).isEqualTo(before.loadedFrom());
        assertThat(upgraded.through()).isEqualTo(before.through());
        assertThat(upgraded.liveRevision()).isZero();
        assertThat(upgraded.batchId()).isZero();
        verifyPeriod(5);
        insert(end-60000+300,null,"timeout");
        drain(100);
        step();
        var resumed=worker().state(false);
        assertThat(resumed.batchId()).isOne();
        assertThat(resumed.liveRevision()).isPositive();
        schema.execute(ds);
        assertThat(worker().state(false)).isEqualTo(resumed);
        verifyPeriod(5);
    }

    private IndicatorProjection worker() {
        return new IndicatorProjection(jdbc,summaries,policy);
    }

    private int step() {
        var tx = new TransactionTemplate(context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return tx.execute(status -> worker().step());
    }

    private AvailabilityCalculation read(int minutes) {
        return new IndicatorReader(jdbc,worker(),summaries,policy,queries).read(List.of(host),minutes,true);
    }

    private void finish() {
        for (int i=0;i<80;i++) if (step()<0) return;
        fail("Projection did not become idle");
    }

    private void verifyPeriod(int minutes) {
        var actual=read(minutes).view(minutes,List.of(host),policy).report();
        var expected=queries.buildAt(List.of(host),List.of(minutes),now).view(minutes,List.of(host),policy).report();
        assertThat(actual.total()).as("period %s",minutes).isEqualTo(expected.total());
        assertThat(actual.observedMillis()).isEqualTo(expected.observedMillis());
        assertThat(actual.series()).isEqualTo(expected.series());
    }

    @Test void prioritizesLiveMinutesThenResumesBackfillAndCorrectsLateSamples() {
        for (int i=1;i<=22;i++) insert(end-i*60000L+100,10d,null);
        insert(end-86400000L+200,null,"timeout");
        drain(100);
        jdbc.update("UPDATE indicator_service SET batch_size=5");
        assertThat(read(5)).isNull();
        step();
        verifyPeriod(5);
        assertThat(read(15)).isNull();
        long floor=worker().state(false).loadedFrom();
        insert(end+200,null,"timeout");
        insert(end-60000+200,null,"timeout");
        summaries.aggregate(boundary(),100,now+60000);
        step();
        assertThat(worker().state(false).loadedFrom()).isEqualTo(floor);
        verifyPeriod(5);
        startAggregation();
        queries=new PacketLossAnalysisService(summaries,policy,60000);
        finish();
        for (int minutes:AvailabilityDashboard.MINUTES) verifyPeriod(minutes);
        insert(end-60000+300,14d,null);
        summaries.aggregate(boundary(),100,now+60000);
        finish();
        verifyPeriod(5);
        verifyPeriod(1440);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM indicator_late",Long.class)).isZero();
    }

    @Test void readsOnlyPublishedTiersBeforeAndAfterCleanup() {
        long day=86400000L;
        for (int days:List.of(1,16,30,31,180,400)) {
            insert(end-days*day,10d,null);
            insert(end-days*day+60000,null,"timeout");
        }
        drain(100);
        for (int level=0;level<2;level++) {
            while (summaries.promoteHistory(AvailabilitySettings.seed(),end,level)>0) {}
        }
        finish();
        for (int minutes:List.of(1440,43200,129600,525600,1051200)) verifyPeriod(minutes);
        while (summaries.deleteMarkedHistory(10)>0) {}
        summaries.aggregate(boundary(),100,now+300000);
        for (int level=0;level<2;level++) {
            while (summaries.promoteHistory(AvailabilitySettings.seed(),end+300000,level)>0) {}
        }
        finish();
        for (int minutes:List.of(1440,43200,129600,525600,1051200)) verifyPeriod(minutes);
    }

    @Test void disabledWorkerKeepsItsCheckpointAndFailedWritesRollBack() {
        insert(end-300000+500,12d,null);
        drain(100);
        jdbc.update("UPDATE indicator_service SET enabled=false");
        assertThat(step()).isNegative();
        assertThat(read(5)).isNull();
        jdbc.update("UPDATE indicator_service SET enabled=true");
        jdbc.execute("ALTER TABLE availability_indicator ADD CONSTRAINT fail_write CHECK (healthy=0)");
        assertThatThrownBy(this::step).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(worker().state(false).through()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_trend",Long.class)).isZero();
        jdbc.execute("ALTER TABLE availability_indicator DROP CONSTRAINT fail_write");
        finish();
        summaries.aggregate(boundary(),100,now+60000);
        finish();
        verifyPeriod(5);
        verifyPeriod(15);
    }
}
