package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService.Key;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import static br.com.scriptping.availability.AvailabilityCalculation.Observation;

/** A transaction's net changes. Expiration always removes a prefix, so the
 * latest measurement remains valid until the last sample leaves the bucket. */
final class IndicatorDeltas {
    record Sample(long at, Key key, Observation counts) {}
    record Cell(int minutes, long start, Key key) {}
    private final Map<Cell,Observation> trends = new HashMap<>();
    private final Map<Cell,Observation> totals = new HashMap<>();
    private final Map<Key,long[]> endpoints = new HashMap<>();
    private final PacketLossPolicy policy;
    private final Map<Long,Long> midnights = new HashMap<>();

    void observe(Sample s) {
        var times = endpoints.computeIfAbsent(s.key(), k -> new long[]{Long.MAX_VALUE,0,0});
        times[0] = Math.min(times[0],s.at());
        times[1] = Math.max(times[1],s.counts().lastSampleAt());
        if (s.counts().metrics().total()>0) times[2] = Math.max(times[2],s.counts().lastSampleAt());
    }

    IndicatorDeltas(PacketLossPolicy policy) { this.policy = policy; }

    static Sample sample(ResultSet rs, int row) throws SQLException {
        return new Sample(rs.getLong(1), new Key(rs.getString(2), rs.getString(3)),
            new Observation(rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7),
                rs.getDouble(8), rs.getLong(9), rs.getLong(10)));
    }

    long bucket(AvailabilityPeriod period, long at) {
        long size = period.bucketMinutes()*60_000L;
        // Use the same local midnight and two-day alignment as AvailabilityPeriod.
        long day = java.time.Instant.ofEpochMilli(at).atZone(AvailabilityPeriod.ZONE).toLocalDate().toEpochDay();
        if (period.bucketMinutes() == 2880) day -= Math.floorMod(day,2);
        long midnight = midnights.computeIfAbsent(day,d -> java.time.LocalDate.ofEpochDay(d)
            .atStartOfDay(AvailabilityPeriod.ZONE).toInstant().toEpochMilli());
        return Math.max(policy.version(at),midnight + Math.floorDiv(at-midnight,size)*size);
    }

    void apply(AvailabilityPeriod period, Sample s, boolean remove) {
        var c = s.counts();
        long at = c.lastSampleAt();
        if (remove) c = new Observation(-c.healthy(), -c.degraded(), -c.lost(), -c.errors(),
            -c.latencySum(), at, -c.validMinutes());
        trends.merge(new Cell(period.minutes(),bucket(period,at),s.key()),c,Observation::plus);
        totals.merge(new Cell(period.minutes(),policy.version(at),s.key()),c,Observation::plus);
    }

    int hosts() { return endpoints.size(); }
    int indicators() { return totals.size(); }

    void flush(JdbcTemplate db, boolean postgres) {
        if (!endpoints.isEmpty()) {
            var args = new ArrayList<Object[]>();
            endpoints.forEach((k,t) -> args.add(new Object[]{k.host(),k.target(),t[0],t[1],t[2]}));
            db.batchUpdate("""
                MERGE INTO indicator_endpoint t USING (VALUES (CAST(? AS VARCHAR),CAST(? AS VARCHAR),
                    CAST(? AS BIGINT),CAST(? AS BIGINT),CAST(? AS BIGINT))) d(host_id,target,first_at,last_at,valid_at)
                ON t.host_id=d.host_id AND t.target=d.target
                WHEN MATCHED THEN UPDATE SET first_at=LEAST(t.first_at,d.first_at),
                    last_at=GREATEST(t.last_at,d.last_at),valid_at=GREATEST(t.valid_at,d.valid_at)
                WHEN NOT MATCHED THEN INSERT (host_id,target,first_at,last_at,valid_at)
                    VALUES(d.host_id,d.target,d.first_at,d.last_at,d.valid_at)
                """,args);
        }
        write(db,postgres,"ping_trend","bucket_at",trends);
        write(db,postgres,"availability_indicator","policy_at",totals);
    }

    private static void write(JdbcTemplate db, boolean postgres, String table, String time,
                              Map<Cell,Observation> changes) {
        String columns = "period_minutes,"+time+",host_id,target,healthy,degraded,lost,errors,latency_sum,last_sample_at,valid_minutes";
        String match = "period_minutes,"+time+",host_id,target";
        String update = """
            healthy=t.healthy+d.healthy,degraded=t.degraded+d.degraded,lost=t.lost+d.lost,
            errors=t.errors+d.errors,latency_sum=t.latency_sum+d.latency_sum,
            last_sample_at=GREATEST(t.last_sample_at,d.last_sample_at),valid_minutes=t.valid_minutes+d.valid_minutes
            """;
        var args = new ArrayList<Object[]>();
        var prune = new HashSet<List<Number>>();
        changes.forEach((cell,c) -> {
            long n = c.healthy()+c.degraded()+c.lost()+c.errors();
            if (n<=0) prune.add(List.of(cell.minutes(),cell.start()));
            args.add(new Object[]{cell.minutes(),cell.start(),cell.key().host(),cell.key().target(),
                c.healthy(),c.degraded(),c.lost(),c.errors(),c.latencySum(),c.lastSampleAt(),c.validMinutes()});
        });
        if (args.isEmpty()) return;
        if (postgres) {
            for (int i=0;i<args.size();i+=1000) {
                var part = args.subList(i,Math.min(args.size(),i+1000));
                db.update("INSERT INTO "+table+" AS t ("+columns+") VALUES "
                    +String.join(",",Collections.nCopies(part.size(),"(?,?,?,?,?,?,?,?,?,?,?)"))
                    +" ON CONFLICT ("+match+") DO UPDATE SET "+update.replace("d.","excluded."),
                    part.stream().flatMap(Arrays::stream).toArray());
            }
        } else {
            db.batchUpdate("MERGE INTO "+table+" t USING (VALUES (CAST(? AS INT),CAST(? AS BIGINT),"
                +"CAST(? AS VARCHAR),CAST(? AS VARCHAR),CAST(? AS BIGINT),CAST(? AS BIGINT),CAST(? AS BIGINT),"
                +"CAST(? AS BIGINT),CAST(? AS DOUBLE PRECISION),CAST(? AS BIGINT),CAST(? AS BIGINT))) d("+columns+") "
                +"ON t.period_minutes=d.period_minutes AND t."+time+"=d."+time+" AND t.host_id=d.host_id AND t.target=d.target "
                +"WHEN MATCHED THEN UPDATE SET "+update+" WHEN NOT MATCHED THEN INSERT ("+columns+") VALUES (d."
                +columns.replace(",",",d.")+")",args);
        }
        if (!prune.isEmpty()) db.batchUpdate("DELETE FROM "+table+" WHERE period_minutes=? AND "+time
            +"=? AND healthy+degraded+lost+errors=0",prune.stream().map(List::toArray).toList());
    }
}
