package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;

class HistoricalIndicatorReaderTests extends MinuteTestSupport {
    private PacketLossPolicy policy = new PacketLossPolicy();

    private IndicatorProjection projection() { return new IndicatorProjection(jdbc, summaries, policy); }
    private HistoricalIndicatorReader reader() { return new HistoricalIndicatorReader(jdbc, summaries, projection()); }
    private PacketLossAnalysisService hybrid() { return new PacketLossAnalysisService(summaries, policy, reader()); }

    private void publish() {
        var tx = new TransactionTemplate(context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
        for (int i = 0; i < 100; i++) if (tx.execute(s -> projection().step()) < 0) return;
        fail("Projection did not finish");
    }

    private void compare(List<Host> hosts, long from, long to, AvailabilityPeriod period) {
        var expected = queries.historical(hosts, from, to, period);
        var actual = hybrid().historical(hosts, from, to, period);
        assertThat(actual.report().total()).isEqualTo(expected.report().total());
        assertThat(actual.report().series()).isEqualTo(expected.report().series());
        assertThat(actual.report().observedMillis()).isEqualTo(expected.report().observedMillis());
        assertThat(actual.report().lastSampleAt()).isEqualTo(expected.report().lastSampleAt());
        assertThat(actual.hosts()).isEqualTo(expected.hosts());
    }

    @Test void reusesLargestCompleteCellsAndReadsOnlyTheUncoveredEdges() {
        var other = new Host("b", "Other", "127.0.0.2", List.of());
        long from = end - 3 * 3600000L - 180000;
        long to = end - 120000;
        for (long at : new long[]{from, from+60000, end-3*3600000L, end-2*3600000L, end-3600000L, to-60000, to}) {
            insert(at, 10d, null);
            insert(other, at, null, "timeout", 20);
        }
        insert(end-3600000L+200, 32d, null);
        insert(end-3600000L+300, null, "Coletor: SEND_ERROR");
        drain(100);
        publish();
        var option = new AvailabilityPeriod(181, "", 60, 0);
        var plan = reader().plan(option.intervals(from, to));
        assertThat(plan.published()).containsKey(10080); // complete one-hour bucket
        assertThat(plan.published().get(10080)).hasSize(2);
        compare(List.of(host, other), from, to, option);
        compare(List.of(host), from, to, new AvailabilityPeriod(181, "", 5, 0));
    }

    @Test void fallsBackForPendingLateCorrectionsAndUnpublishedData() {
        long from = end-20*60000L;
        insert(from, 10d, null);
        insert(end-60000, 10d, null);
        drain(100);
        var option = new AvailabilityPeriod(20, "", 5, 0);
        assertThat(reader().plan(option.intervals(from,end)).published()).isEmpty();
        compare(List.of(host), from, end, option);
        publish();
        assertThat(reader().plan(option.intervals(from,end)).published()).isNotEmpty();
        insert(from+200, null, "timeout");
        drain(100);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM indicator_late",Long.class)).isPositive();
        var pending = reader().plan(option.intervals(from,end));
        assertThat(pending.published()).isNotEmpty();
        assertThat(pending.missing()).anyMatch(piece -> piece.from() <= from && piece.to() > from);
        compare(List.of(host), from, end, option);
        publish();
        assertThat(reader().plan(option.intervals(from,end)).published()).isNotEmpty();
        compare(List.of(host), from, end, option);
    }

    @Test void preservesHistoricalPoliciesWhenAChangeSplitsAChartBucket() {
        long change=end-17*60000L;
        var settings=context.getBean(AvailabilitySettings.class);
        var values=new java.util.HashMap<>(settings.current().values());
        values.put("criticalLoss",5d);
        settings.save(1,values,"admin");
        jdbc.update("UPDATE availability_policy_version SET valid_from=? WHERE revision=2",change);
        startAggregation();
        policy=new PacketLossPolicy(context.getBean(AvailabilitySettings.class));
        queries=new PacketLossAnalysisService(summaries,policy,60000);
        for (long at=change-600000;at<end;at+=60000) insert(at,10d,null);
        insert(change-60000,null,"timeout");
        insert(change+60000,null,"timeout");
        drain(100);
        publish();
        var option=new AvailabilityPeriod(27,"",15,0);
        long from=change-600000;
        compare(List.of(host),from,end,option);
        assertThat(hybrid().historical(List.of(host),from,end,option).report().total().rating().versions()).isEqualTo(2);
    }

    @Test void combinesRetainedResolutionsWithoutChangingCoverageOrCounts() {
        long day=86400000L;
        for (long at : new long[]{end-40*day, end-31*day, end-16*day, end-2*day, end-60000}) {
            insert(at,10d,null);
            insert(at+60000,null,"timeout");
        }
        drain(100);
        for (int level=0;level<2;level++) while (summaries.promoteHistory(AvailabilitySettings.seed(),end,level)>0) {}
        publish();
        var option = new AvailabilityPeriod(40*1440,"",1440,0);
        long from=end-40*day-60000;
        var intervals = summaries.availableIntervals(option.intervals(from,end));
        assertThat(reader().plan(intervals).published()).isNotEmpty();
        compare(List.of(host), from, end, option);
        while (summaries.deleteMarkedHistory(10)>0) {}
        compare(List.of(host), from, end, option);
    }
}
