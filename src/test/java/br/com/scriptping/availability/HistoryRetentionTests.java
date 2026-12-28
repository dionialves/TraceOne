package br.com.scriptping.availability;

import br.com.scriptping.aggregation.AggregationResolution;
import br.com.scriptping.zabbix.Host;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class HistoryRetentionTests extends MinuteTestSupport {
    private static final long DAY=86_400_000L;

    private void cascade(long at) {
        for (int level=0;level<AggregationResolution.PROMOTION_SOURCES.size();level++)
            while(summaries.promoteHistory(AvailabilitySettings.seed(),at,level)>0) {}
    }
    private void advance(long at) {
        summaries.aggregate(boundary(),100,at);
        cascade(at);
    }
    private void clean() {
        while(summaries.deleteMarkedHistory(1)>0) {}
    }

    @Test void freshDatabaseCreatesOnlyMinutesThenPromotesSequentiallyByAge() {
        long at=Math.floorDiv(end,172800000L)*172800000L;
        insert(at,10d,null);
        insert(at+60000,30d,null);
        insert(at+120000,null,"Tempo esgotado");
        drain(10);
        advance(at+14*DAY);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate WHERE resolution<>60000",Long.class)).isZero();
        assertThat(count("total_pings")).isEqualTo(3);
        advance(at+16*DAY);
        assertThat(jdbc.queryForList("SELECT DISTINCT resolution FROM ping_aggregate WHERE resolution<>60000",Long.class)).containsExactly(120000L);
        assertThat(count("total_pings")).isEqualTo(3); // marked but not physically removed
        var result=summaries.historicalTotals(at,at+300000,List.of(host),true);
        assertThat(result.totals().values().iterator().next().total()).isEqualTo(3);
        assertThat(result.validHostMinutes()).isEqualTo(3);
        assertThat(summaries.deleteMarkedHistory(1)).isOne();
        assertThat(count("total_pings")).isEqualTo(2);
        clean();
        assertThat(count("total_pings")).isZero();
        for(int days:new int[]{31,61,91,121,151,201,366,731,1096,1826,2558}) {
            advance(at+days*DAY+172800000L);
            clean();
            assertThat(jdbc.queryForList("SELECT DISTINCT resolution FROM ping_aggregate WHERE resolution<>60000",Long.class))
                .containsExactly(300000L);
            var row=jdbc.queryForMap("SELECT SUM(healthy) healthy,SUM(degraded) degraded,SUM(lost) lost,SUM(latency_sum) latency,SUM(valid_minutes) coverage, MIN(latency_min) minimum, MAX(latency_max) maximum FROM ping_aggregate WHERE resolution=300000");
            assertThat(((Number)row.get("healthy")).longValue()).isOne();
            assertThat(((Number)row.get("degraded")).longValue()).isOne();
            assertThat(((Number)row.get("lost")).longValue()).isOne();
            assertThat(((Number)row.get("latency")).doubleValue()).isEqualTo(40);
            assertThat(((Number)row.get("coverage")).longValue()).isEqualTo(3);
            assertThat(((Number)row.get("minimum")).doubleValue()).isEqualTo(10);
            assertThat(((Number)row.get("maximum")).doubleValue()).isEqualTo(30);
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_history_retention WHERE resolution>=300000",Long.class)).isZero();
    }

    @Test void expiredResolutionIsMarkedAndCoarserHistoryIsStillAvailableAfterRestart() {
        long old=end-20*DAY;
        long older=end-400*DAY;
        insert(old,10d,null);
        insert(old+60000,null,"Tempo esgotado");
        insert(older,30d,null);
        insert(end-60000,20d,null);
        drain(100);
        cascade(end);
        assertThat(count("total_pings")).isEqualTo(4);
        var report=queries.viewAt(List.of(host),1051200,now).report();
        assertThat(report.total().totalPings()).isEqualTo(4);
        assertThat(report.total().latency()).isEqualTo(20d);
        assertThat(report.total().loss()).isEqualTo(25d);
        assertThat(report.observedMillis()).isEqualTo(240000L);
        startAggregation();
        queries=new PacketLossAnalysisService(summaries,new PacketLossPolicy(),60000);
        cascade(end);
        clean();
        assertThat(count("total_pings")).isOne();
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate WHERE resolution=120000",Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate WHERE resolution=300000",Long.class)).isEqualTo(1);
        report=queries.viewAt(List.of(host),1051200,now).report();
        assertThat(report.total().totalPings()).isEqualTo(4);
    }

    @Test void nonDivisibleGridPromotesWithoutSplittingMeasurementsOrDuplicating() {
        long at=Math.floorDiv(end-40*DAY,1800000)*1800000;
        for(int i=0;i<30;i++) insert(at+i*60000L,(double)i,null);
        drain(100);
        var values=new HashMap<>(AvailabilitySettings.seed().values());
        values.put("batch",3d);
        var config=new AvailabilitySettings.Values(values);
        for(int level=0;level<AggregationResolution.PROMOTION_SOURCES.size();level++) {
            br.com.scriptping.aggregation.MinuteAggregationService.Promotion batch;
            do {
                batch=summaries.promoteHistoryDetailed(config,end,level);
                assertThat(batch.sourceRows()).isLessThanOrEqualTo(3);
            } while(batch.pending()>0);
        }
        clean();
        assertThat(jdbc.queryForList("SELECT DISTINCT resolution FROM ping_aggregate WHERE resolution<>60000",Long.class)).containsExactly(300000L);
        for(int i=0;i<30;i+=5) {
            var result=summaries.historicalTotals(at+i*60000L,at+(i+5)*60000L,List.of(host),true);
            var summary=result.totals().values().iterator().next();
            assertThat(summary.total()).isEqualTo(5);
            assertThat(summary.sum()).isEqualTo(5*i+10);
        }
        advance(at+95*DAY);
        clean();
        assertThat(jdbc.queryForList("SELECT DISTINCT resolution FROM ping_aggregate WHERE resolution<>60000",Long.class)).containsExactly(300000L);
        for(int i=0;i<30;i+=15) {
            var summary=summaries.historicalTotals(at+i*60000L,at+(i+15)*60000L,List.of(host),true).totals().values().iterator().next();
            assertThat(summary.total()).isEqualTo(15);
            assertThat(summary.sum()).isEqualTo(15*i+105);
        }
    }

    @Test void oldPartialRangesDoNotInventFineResolutionOrDuplicateSamples() {
        long old=Math.floorDiv(end-20*DAY,600000)*600000;
        insert(old,10d,null);
        insert(old+60000,20d,null);
        drain(10);
        cascade(end);
        clean();
        var intervals=summaries.availableIntervals(List.of(
            new AvailabilityPeriod.Interval(old,old+60000,false),
            new AvailabilityPeriod.Interval(old+60000,old+120000,false)));
        assertThat(intervals).hasSize(1);
        var buckets=summaries.historicalBuckets(intervals,List.of(host),true);
        assertThat(buckets).hasSize(1);
        assertThat(buckets.getFirst().summary().total()).isEqualTo(2);
        assertThat(summaries.availableIntervals(List.of(
            new AvailabilityPeriod.Interval(old,old+60000,false)))).isEmpty();
    }

    @Test void legacySettingsAreLoadedWithNewRetentionDefaultsAndNoPublicationFields() {
        String old=AvailabilitySettings.seed().values().entrySet().stream()
            .filter(e->!e.getKey().startsWith("retain") && !e.getKey().startsWith("cleanup"))
            .map(e->e.getKey()+"="+e.getValue()).collect(java.util.stream.Collectors.joining(","))
            + ",cleanup=1,cleanupBatch=1000,cleanupHours=2,publication=12345,publicationDelay=456,retain5=60,retain10=90,retain1440=1825,retain2880=2555";
        jdbc.update("UPDATE availability_settings SET settings=? WHERE id=1",old);
        jdbc.update("UPDATE availability_policy_version SET settings=? WHERE revision=1",old);
        startAggregation();
        var settings=context.getBean(AvailabilitySettings.class).current();
        assertThat(settings.number("retain1")).isEqualTo(15);
        assertThat(settings.number("cleanupMinutes")).isEqualTo(120);
        assertThat(settings.number("cleanupTimeout")).isEqualTo(15);
        assertThat(settings.values()).doesNotContainKeys("cleanupHours");
        assertThat(settings.values()).doesNotContainKeys("publication","publicationDelay","retain5","retain10","retain1440","retain2880");
    }

    @Test void migrationRemovesObsoleteIndicatorTablesAndRedundantRollupsWithoutLosingMinutes() {
        insert(end-60000,10d,null);
        drain(10);
        jdbc.execute("CREATE TABLE availability_snapshot(id INT)");
        jdbc.execute("CREATE TABLE availability_change(id INT)");
        jdbc.execute("CREATE TABLE availability_change_state(id INT)");
        jdbc.update("UPDATE ping_aggregation_progress SET rollup_format=0");
        jdbc.execute("CREATE TABLE ping_minute AS SELECT host_id,target,bucket_at AS minute_at,total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,latency_min,latency_max FROM ping_aggregate WHERE resolution=60000");
        jdbc.execute("CREATE TABLE ping_rollup AS SELECT host_id,target,CAST(3600000 AS BIGINT) AS resolution,bucket_at,total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,valid_minutes FROM ping_aggregate WHERE resolution=60000");
        jdbc.update("DELETE FROM ping_aggregate");
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(new org.springframework.core.io.ClassPathResource("schema.sql")).execute(ds);
        new br.com.scriptping.aggregation.LegacyAggregateMigration(ds, 1).migrate();
        drain(10);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) IN ('availability_snapshot','availability_change','availability_change_state')",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate WHERE resolution<>60000",Long.class)).isZero();
        assertThat(count("total_pings")).isOne();
    }

    @Test void unificationMigratesBothLegacyTablesAndLateMinuteAfterRestart() {
        long old=Math.floorDiv(end-20*DAY,120000L)*120000L;
        long recent=end-6*3600000L;
        insert(old,10d,null);
        insert(old+60000,30d,null);
        insert(recent,15d,null);
        // A minute with only collector errors does not yet contribute valid coverage.
        insert(recent+60000,null,"Coletor: SEND_ERROR");
        drain(10);
        cascade(end);
        clean();
        long rawCursor=summaries.progress().rawCursor();
        var marks=jdbc.queryForList("SELECT * FROM ping_history_retention ORDER BY resolution");
        // Simulate the two-table schema, including a partially committed migration;
        // the recent minute is already copied, the other data still lives in the old tables.
        jdbc.execute("""
            CREATE TABLE ping_minute AS SELECT host_id,target,bucket_at AS minute_at,
                total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,latency_min,latency_max
            FROM ping_aggregate WHERE resolution=60000
            """);
        jdbc.execute("""
            CREATE TABLE ping_rollup AS SELECT host_id,target,resolution,bucket_at,total_pings,
                healthy,degraded,lost,errors,latency_sum,last_sample_at,valid_minutes
            FROM ping_aggregate WHERE resolution<>60000
            """);
        jdbc.update("DELETE FROM ping_aggregate WHERE resolution<>60000 OR bucket_at<>?",recent);
        var schema=new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("schema.sql"));
        schema.execute(ds);
        var migration = new br.com.scriptping.aggregation.LegacyAggregateMigration(ds, 1);
        assertThat(migration.migrateBatch()).isTrue();
        assertThat(jdbc.queryForObject("SELECT processed_rows FROM ping_aggregate_migration WHERE id=1", Long.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_minute", Long.class)).isEqualTo(2);
        schema.execute(ds);
        new br.com.scriptping.aggregation.LegacyAggregateMigration(ds, 1).migrate();
        new br.com.scriptping.aggregation.LegacyAggregateMigration(ds, 1).migrate();
        startAggregation();
        assertThat(summaries.progress().rawCursor()).isEqualTo(rawCursor);
        assertThat(jdbc.queryForList("SELECT * FROM ping_history_retention ORDER BY resolution")).isEqualTo(marks);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) IN ('ping_minute','ping_rollup')",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate",Long.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT SUM(valid_minutes) FROM ping_aggregate",Long.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT latency_min FROM ping_aggregate WHERE resolution=60000 AND bucket_at=?",Double.class,recent)).isEqualTo(15d);

        insert(recent+1000,5d,null);
        insert(recent+61000,25d,null);
        drain(1);
        drain(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate WHERE resolution=60000",Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate",Long.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject("SELECT SUM(valid_minutes) FROM ping_aggregate",Long.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT latency_min FROM ping_aggregate WHERE resolution=60000 AND bucket_at=?",Double.class,recent)).isEqualTo(5d);
        assertThat(jdbc.queryForObject("SELECT latency_max FROM ping_aggregate WHERE resolution=60000 AND bucket_at=?",Double.class,recent)).isEqualTo(15d);
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate WHERE resolution=120000",Long.class)).isEqualTo(2);
    }

    @Test void legacyMigrationRollsBackBatchWhenCheckpointCannotBeCommitted() {
        insert(end-120000,10d,null);
        insert(end-60000,20d,null);
        drain(10);
        jdbc.execute("""
            CREATE TABLE ping_minute AS SELECT host_id,target,bucket_at AS minute_at,
                total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,latency_min,latency_max
            FROM ping_aggregate
            """);
        jdbc.execute("""
            CREATE TABLE ping_rollup AS SELECT host_id,target,resolution,bucket_at,
                total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,valid_minutes
            FROM ping_aggregate WHERE 1=0
            """);
        jdbc.update("DELETE FROM ping_aggregate");
        var migration = new br.com.scriptping.aggregation.LegacyAggregateMigration(ds, 1);
        assertThat(migration.migrateBatch()).isTrue();
        jdbc.execute("ALTER TABLE ping_aggregate_migration ADD CONSTRAINT reject_checkpoint CHECK (processed_rows<=1)");
        assertThatThrownBy(migration::migrateBatch).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate", Long.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT processed_rows FROM ping_aggregate_migration", Long.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_minute", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_rollup", Long.class)).isZero();

        jdbc.execute("ALTER TABLE ping_aggregate_migration DROP CONSTRAINT reject_checkpoint");
        new br.com.scriptping.aggregation.LegacyAggregateMigration(ds, 1).migrate();
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name) IN ('ping_minute','ping_rollup')", Long.class)).isZero();
    }

    @Test void failedMarkRollsBackDestinationAndRetryDoesNotDuplicate() {
        long at=Math.floorDiv(end-20*DAY,120000L)*120000L;
        insert(at,10d,null);
        insert(at+60000,20d,null);
        drain(10);
        jdbc.execute("ALTER TABLE ping_history_retention ADD CONSTRAINT reject_mark CHECK (resolution<>60000)");
        assertThatThrownBy(() -> summaries.promoteHistory(AvailabilitySettings.seed(),end,0))
            .isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate WHERE resolution<>60000",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_history_retention",Long.class)).isZero();
        assertThat(count("total_pings")).isEqualTo(2);
        jdbc.execute("ALTER TABLE ping_history_retention DROP CONSTRAINT reject_mark");
        cascade(end);
        cascade(end);
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate WHERE resolution=120000",Long.class)).isEqualTo(2);
        clean();
        assertThat(count("total_pings")).isZero();
    }

    @Test void migrationRefusesToDiscardOnlyRemainingCoarseHistory() {
        long at=Math.floorDiv(end-20*DAY,120000L)*120000L;
        insert(at,10d,null);
        drain(10);
        cascade(end);
        clean();
        jdbc.update("UPDATE ping_aggregation_progress SET rollup_format=2");
        assertThatThrownBy(() -> summaries.aggregate(boundary(),100,end))
            .isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate WHERE resolution<>60000",Long.class)).isOne();
        assertThatThrownBy(() -> summaries.historicalTotals(at,at+120000,List.of(host),true))
            .isInstanceOf(IllegalStateException.class);
    }

    @Test void historicalTransactionsRespectLimitAndResumeWithoutPublishingPartialBuckets() {
        long at=Math.floorDiv(end-20*DAY,120000L)*120000L;
        advance(end);
        var rows=new ArrayList<Object[]>();
        for(int i=0;i<523;i++) {
            String id=String.format("host-%04d",i);
            rows.add(new Object[]{id,"127.0.0.1",at,1,1,0,0,0,10d,at,1,10d,10d});
            rows.add(new Object[]{id,"127.0.0.1",at+60000,1,0,1,0,0,30d,at+60000,1,30d,30d});
        }
        // Initialize without promoting any expired data; reset the empty test frontiers.
        jdbc.update("DELETE FROM ping_history_retention");
        jdbc.batchUpdate("""
            INSERT INTO ping_aggregate(host_id,target,resolution,bucket_at,total_pings,healthy,degraded,lost,
                errors,latency_sum,last_sample_at,valid_minutes,latency_min,latency_max)
            VALUES(?,?,60000,?,?,?,?,?,?,?,?,?,?,?)
            """,rows);
        var values=new HashMap<>(AvailabilitySettings.seed().values());
        values.put("batch",100d);
        var config=new AvailabilitySettings.Values(values);
        var selected=new Host("host-0000","Example","127.0.0.1",List.of());
        var first=summaries.promoteHistoryDetailed(config,end,0);
        assertThat(first.sourceRows()).isEqualTo(100);
        assertThat(first.pending()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_history_retention",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT through_at FROM ping_history_promotion WHERE resolution=60000",Long.class)).isEqualTo(at+120000);
        assertThat(context.getBean(br.com.scriptping.ingestion.SampleIngestionRepository.class).retainedMinuteFrom()).isEqualTo(at+120000);
        assertThat(summaries.deleteMarkedHistory(10000)).isZero();
        assertThat(summaries.historicalTotals(at,at+120000,List.of(selected),true).totals().values().iterator().next().total()).isEqualTo(2);
        assertThat(summaries.availableIntervals(List.of(new AvailabilityPeriod.Interval(at,at+60000,false)))).hasSize(1);

        // Restart mid-window. A later minute outside the frozen interval is still writable.
        startAggregation();
        insert(at+120000,15d,null);
        drain(100);
        assertThat(count("total_pings")).isEqualTo(1047);
        // Extend retention: finish what is already in flight, but do not freeze new data.
        var longer=new HashMap<>(values);
        longer.put("retain1",25d);
        var changed=new AvailabilitySettings.Values(longer);
        for(int i=0;i<9;i++) {
            var next=summaries.promoteHistoryDetailed(changed,end,0);
            assertThat(next.sourceRows()).isEqualTo(100);
            assertThat(next.pending()).isOne();
        }
        // Roll back the last transaction after it has updated destination rows.
        jdbc.execute("ALTER TABLE ping_history_retention ADD CONSTRAINT reject_partial_mark CHECK (resolution<>60000)");
        assertThatThrownBy(() -> summaries.promoteHistoryDetailed(changed,end,0)).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate WHERE resolution=120000",Long.class)).isEqualTo(1000);
        assertThat(summaries.deleteMarkedHistory(10000)).isZero();
        jdbc.execute("ALTER TABLE ping_history_retention DROP CONSTRAINT reject_partial_mark");
        var last=summaries.promoteHistoryDetailed(changed,end,0);
        assertThat(last.sourceRows()).isEqualTo(46);
        assertThat(last.pending()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_history_promotion",Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate WHERE resolution=120000",Long.class)).isEqualTo(523);
        assertThat(jdbc.queryForObject("SELECT SUM(total_pings) FROM ping_aggregate WHERE resolution=120000",Long.class)).isEqualTo(1046);
        var result=summaries.historicalTotals(at,at+120000,List.of(selected),true);
        assertThat(result.totals().values().iterator().next().total()).isEqualTo(2);
        assertThat(result.totals().values().iterator().next().sum()).isEqualTo(40d);
        assertThat(result.validHostMinutes()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT MIN(latency_min) FROM ping_aggregate WHERE resolution=120000",Double.class)).isEqualTo(10d);
        assertThat(jdbc.queryForObject("SELECT MAX(latency_max) FROM ping_aggregate WHERE resolution=120000",Double.class)).isEqualTo(30d);
        assertThat(summaries.deleteMarkedHistory(10000)).isEqualTo(1046);
        assertThat(count("total_pings")).isOne();
        assertThat(summaries.promoteHistoryDetailed(changed,end,0).sourceRows()).isZero();
    }

    @Test void fiveMinuteResolutionStopsPromotionAndPreservesLegacyHistoryWithoutDuplication() {
        long at=Math.floorDiv(end,172800000L)*172800000L-2600*DAY;
        long older=at-172800000L;
        advance(end);
        // Emulate committed old 5 -> 10 and 10 -> ... -> 2-day cuts.
        jdbc.update("INSERT INTO ping_history_retention(resolution,retained_from) VALUES(300000,?)",at+600000);
        for(long resolution:new long[]{600000,900000,1800000,3600000,10800000,21600000,43200000,86400000})
            jdbc.update("INSERT INTO ping_history_retention(resolution,retained_from) VALUES(?,?)",resolution,at);
        jdbc.update("INSERT INTO ping_history_retention(resolution,retained_from) VALUES(172800000,?)",at);
        // Keep original rows that have not been cleaned, published coarser rows,
        // and a partial, unpublished destination produced by the old 5 -> 10 stage.
        var rows=List.of(new Object[]{300000L,at,2},new Object[]{600000L,at,2},
            new Object[]{300000L,at+600000,3},new Object[]{600000L,at+600000,1},
            new Object[]{172800000L,older,4});
        for(var row:rows)
            jdbc.update("""
                INSERT INTO ping_aggregate(host_id,target,resolution,bucket_at,total_pings,healthy,degraded,lost,
                    errors,latency_sum,last_sample_at,valid_minutes,latency_min,latency_max)
                VALUES('a','127.0.0.1',?,?,?, ?,0,0,0,?, ?,1,10,10)
                """,row[0],row[1],row[2],row[2],((Integer)row[2])*10d,row[1]);
        jdbc.update("""
            INSERT INTO ping_history_promotion(resolution,through_at,cursor_at,cursor_host,cursor_target)
            VALUES(300000,?,?,?,?)
            """,at+1200000,at+600000,"a","127.0.0.1");
        var cutoffs=jdbc.queryForList("SELECT * FROM ping_history_retention WHERE resolution<>172800000 ORDER BY resolution");
        var schema=new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
            new org.springframework.core.io.ClassPathResource("schema.sql"));
        schema.execute(ds);
        schema.execute(ds);
        startAggregation();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_history_promotion WHERE resolution>=300000",Long.class)).isZero();
        assertThat(jdbc.queryForList("SELECT * FROM ping_history_retention ORDER BY resolution")).isEqualTo(cutoffs);
        var result=summaries.historicalTotals(older,at+900000,List.of(host),true);
        assertThat(result.totals().values().iterator().next().total()).isEqualTo(9);
        assertThat(summaries.earliestByHost(List.of(host)).values()).containsOnly(older);

        for(int level=2;level<12;level++) {
            var promotion=summaries.promoteHistoryDetailed(AvailabilitySettings.seed(),end,level);
            assertThat(promotion.advanced()).isFalse();
        }
        advance(end+3650*DAY);
        clean();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate WHERE resolution>=300000",Long.class)).isEqualTo(5);
        result=summaries.historicalTotals(older,at+900000,List.of(host),true);
        assertThat(result.totals().values().iterator().next().total()).isEqualTo(9);
    }

    @Test void retentionDefaultsAndGroupingMatchConfiguredContract() {
        var settings=AvailabilitySettings.seed();
        assertThat(AggregationResolution.PROMOTION_SOURCES.stream().map(m -> settings.number("retain"+m)).toList())
            .containsExactly(15,30);
        assertThat(AvailabilityDashboard.MINUTES.stream().map(m->AvailabilityPeriod.of(m).bucketMinutes()).toList())
            .containsExactly(1,1,1,1,1,5,10,10,30,60,720,1440,2880,2880,2880,15);
    }
}
