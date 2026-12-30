package br.com.scriptping.aggregation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;

import br.com.scriptping.zabbix.Host;
import br.com.scriptping.ingestion.PingSample;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MinuteAggregationService {

    static final long MINUTE = 60_000L;
    private static final int MINUTE_LOOKUP_BATCH_SIZE = 500;
    public record Key(String host, String target) {}
    public record Progress(long cursor, long boundary, Long processedAt, long completeThrough, long rawCursor) {
        public Progress(long cursor, long boundary, Long processedAt, long completeThrough) {
            this(cursor, boundary, processedAt, completeThrough, cursor);
        }
    }
    public record Batch(long cursor, long boundary, long rows, int summaries) {}
    public record Summary(String host, String target, long minute, long total, long healthy,
                   long degraded, long lost, long errors, double sum, long last) {
        public Key key() { return new Key(host, target); }
        public br.com.scriptping.availability.HostAvailabilityService.Metrics metrics() {
            var c = new br.com.scriptping.availability.HostAvailabilityService.Counts();
            c.h = healthy;
            c.d = degraded;
            c.p = lost;
            c.e = errors;
            c.sum = sum;
            return c.metrics();
        }
    }

    private final MinuteAggregationRepository repository;
    private final HistoricalAggregation history;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;

    public MinuteAggregationService(MinuteAggregationRepository repository, org.springframework.jdbc.core.JdbcTemplate jdbc) {
        this.history = new HistoricalAggregation(jdbc);
        this.jdbc = jdbc;
        this.repository = repository;
    }

    public Progress progress() {
        return repository.progress().snapshot();
    }

    public long legacyBoundary() {
        return Math.max(repository.latestSampleId(), jdbc.queryForObject(
            "SELECT raw_cursor_id FROM ping_aggregation_progress WHERE id=1", Long.class));
    }

    /** Hold the ingestion guard only while capturing the committed boundary. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public long committedBoundary() {
        repository.lockIngestion();
        return legacyBoundary();
    }

    @Transactional
    public Batch aggregate(long boundary, int pageSize, long now) {
        if (pageSize < 1) {
            throw new IllegalArgumentException("Page size must be positive");
        }

        var checkpoint = repository.lockProgress();
        Progress previous = checkpoint.snapshot();
        history.initialize();
        if (boundary < previous.rawCursor()) {
            return new Batch(previous.rawCursor(), boundary, 0, 0);
        }

        var samples = repository.samples(previous.rawCursor(), boundary, PageRequest.of(0, pageSize));
        var contributions = new HashMap<AggregateKey, Summary>();
        for (PingSample sample : samples) {
            if (sample.hostId().startsWith(br.com.scriptping.ingestion.ClientPingSessions.PREFIX)) continue;
            long minute = minuteAt(sample.measuredAt());
            var key = new AggregateKey(new HostTarget(sample.hostId(), sample.target()), MINUTE, minute);
            contributions.merge(key, summarize(sample, minute), MinuteAggregationService::combine);
        }

        var existing = new HashMap<AggregateKey, PingAggregate>();
        var keys = new ArrayList<>(contributions.keySet());
        for (int start = 0; start < keys.size(); start += MINUTE_LOOKUP_BATCH_SIZE) {
            int end = Math.min(start + MINUTE_LOOKUP_BATCH_SIZE, keys.size());
            for (PingAggregate stored : repository.minutes(keys.subList(start, end))) {
                existing.put(stored.getId(), stored);
            }
        }
        long through = samples.isEmpty() ? boundary : samples.getLast().id();
        long revision = through > previous.rawCursor() ? Math.max(previous.cursor() + 1, through) : previous.cursor();
        long minuteFloor=history.frozenMinuteFrom();
        var legacyCoverage = legacyCoverage(keys, existing);
        var legacyKeys = legacyCoverage.keySet();
        var legacyUpdates = new ArrayList<Object[]>();
        var additions = new ArrayList<PingAggregate>();
        var late = new ArrayList<Object[]>();
        contributions.forEach((key, contribution) -> {
            if (key.bucketAt()<minuteFloor) throw new IllegalStateException("Raw sample is older than the consolidated minute frontier: "+key.bucketAt());
            var stored = existing.get(key);
            if (key.bucketAt() < previous.completeThrough()) {
                boolean valid = contribution.healthy()+contribution.degraded()+contribution.lost()>0;
                boolean covered = stored == null ? legacyCoverage.getOrDefault(key,false)
                    : stored.snapshot().metrics().total()>0;
                late.add(new Object[]{revision, key.bucketAt(), contribution.host(), contribution.target(),
                    contribution.healthy(), contribution.degraded(), contribution.lost(), contribution.errors(),
                    contribution.sum(), contribution.last(), valid && !covered ? 1 : 0});
            }
            if (legacyKeys.contains(key)) {
                legacyUpdates.add(new Object[]{contribution.total(),contribution.healthy(),contribution.degraded(),
                    contribution.lost(),contribution.errors(),contribution.sum(),contribution.last(),
                    key.endpoint().host(),key.endpoint().target(),key.bucketAt()});
            } else if (stored == null) {
                additions.add(new PingAggregate(key, contribution));
            } else {
                stored.setSummary(combine(stored.snapshot(), contribution));
            }
        });
        repository.saveAllAndFlush(additions);
        // Only already closed minutes need a correction. The projection consumes these
        // deltas in the same transaction that advances its own checkpoint.
        if (!late.isEmpty()) jdbc.batchUpdate("""
            INSERT INTO indicator_late(revision,bucket_at,host_id,target,healthy,degraded,lost,
                errors,latency_sum,last_sample_at,valid_minutes) VALUES(?,?,?,?,?,?,?,?,?,?,?)
            """, late);
        if (!legacyUpdates.isEmpty()) jdbc.batchUpdate("""
            UPDATE ping_minute SET total_pings=total_pings+?,healthy=healthy+?,degraded=degraded+?,
                lost=lost+?,errors=errors+?,latency_sum=latency_sum+?,last_sample_at=GREATEST(last_sample_at,?)
            WHERE host_id=? AND target=? AND minute_at=?
            """,legacyUpdates);
        updateExtremes(samples, contributions, legacyKeys);

        long complete = through == boundary
            ? Math.max(previous.completeThrough(), minuteAt(now))
            : previous.completeThrough();
        long processedAt = previous.processedAt() == null ? now : Math.max(now, previous.processedAt());
        checkpoint.setProgress(new Progress(revision, revision + Math.max(0, boundary - through), processedAt, complete, through));
        return new Batch(through, boundary, samples.size(), contributions.size());
    }

    /** Existing uncopied minutes retain ownership; genuinely new keys go to ping_aggregate. */
    private Map<AggregateKey,Boolean> legacyCoverage(List<AggregateKey> keys, Map<AggregateKey, PingAggregate> existing) {
        var found = new HashMap<AggregateKey,Boolean>();
        if (keys.isEmpty() || !new LegacyAggregateMigration(jdbc).exists("ping_minute")) return found;
        var missing = keys.stream().filter(k -> !existing.containsKey(k)).toList();
        for (int start=0; start<missing.size(); start+=MINUTE_LOOKUP_BATCH_SIZE) {
            var chunk=missing.subList(start,Math.min(start+MINUTE_LOOKUP_BATCH_SIZE,missing.size()));
            var args=new ArrayList<Object>();
            chunk.forEach(k -> { args.add(k.endpoint().host()); args.add(k.endpoint().target()); args.add(k.bucketAt()); });
            jdbc.query("SELECT host_id,target,minute_at,healthy+degraded+lost>0 FROM ping_minute WHERE (host_id,target,minute_at) IN ("
                + String.join(",",Collections.nCopies(chunk.size(),"(?,?,?)")) + ")",rs -> {
                found.put(new AggregateKey(new HostTarget(rs.getString(1),rs.getString(2)),MINUTE,rs.getLong(3)),rs.getBoolean(4));
            },args.toArray());
        }
        return found;
    }

    /** Extrema are maintained by the scheduled aggregation, never the ACK path. */
    private void updateExtremes(List<PingSample> samples, Map<AggregateKey, Summary> contributions, Set<AggregateKey> legacyKeys) {
        var extremes = new HashMap<AggregateKey, double[]>();
        for (var sample : samples) {
            if (sample.hostId().startsWith(br.com.scriptping.ingestion.ClientPingSessions.PREFIX)) continue;
            var key = new AggregateKey(new HostTarget(sample.hostId(), sample.target()), MINUTE, minuteAt(sample.measuredAt()));
            if (sample.outcome() == PingSample.SUCCESS) {
                var range = extremes.computeIfAbsent(key,
                    ignored -> new double[]{sample.latency(), sample.latency()});
                range[0] = Math.min(range[0], sample.latency());
                range[1] = Math.max(range[1], sample.latency());
            }
        }
        var ranges = new ArrayList<Object[]>();
        var legacyRanges = new ArrayList<Object[]>();
        extremes.forEach((key, range) -> (legacyKeys.contains(key)?legacyRanges:ranges).add(new Object[]{range[0], range[0], range[1], range[1],
            key.endpoint().host(), key.endpoint().target(), key.bucketAt(),
            contributions.get(key).healthy() + contributions.get(key).degraded()}));
        if (!ranges.isEmpty()) jdbc.batchUpdate("""
            UPDATE ping_aggregate SET latency_min=CASE WHEN latency_min IS NULL THEN ? ELSE LEAST(latency_min,?) END,
                latency_max=CASE WHEN latency_max IS NULL THEN ? ELSE GREATEST(latency_max,?) END
            WHERE host_id=? AND target=? AND resolution=60000 AND bucket_at=?
                AND (latency_min IS NOT NULL OR healthy+degraded=?)
            """, ranges);
        if (!legacyRanges.isEmpty()) jdbc.batchUpdate("""
            UPDATE ping_minute SET latency_min=CASE WHEN latency_min IS NULL THEN ? ELSE LEAST(latency_min,?) END,
                latency_max=CASE WHEN latency_max IS NULL THEN ? ELSE GREATEST(latency_max,?) END
            WHERE host_id=? AND target=? AND minute_at=?
                AND (latency_min IS NOT NULL OR healthy+degraded=?)
            """, legacyRanges);
    }

    public record HistoryTier(long resolution,long from,long to) {}
    public record HistoryLayout(List<HistoryTier> tiers,java.util.function.LongUnaryOperator align) {
        public long start(long time) { return align.applyAsLong(time); }
    }

    public HistoryLayout historyLayout() { return history.layout(); }

    public List<br.com.scriptping.availability.AvailabilityPeriod.Interval> availableIntervals(
        List<br.com.scriptping.availability.AvailabilityPeriod.Interval> intervals) {
        return history.availableIntervals(intervals);
    }

    /** Promote one source level, independently of physical cleanup. */
    public record Promotion(int pending, boolean advanced, int destinationRows, long sourceRows) {}
    @Transactional
    public int promoteHistory(br.com.scriptping.availability.AvailabilitySettings.Values settings,long now,int level) {
        return promoteHistoryDetailed(settings, now, level).pending();
    }

    @Transactional
    public Promotion promoteHistoryDetailed(br.com.scriptping.availability.AvailabilitySettings.Values settings,long now,int level) {
        if(level<0 || level>=AggregationResolution.READABLE_MINUTES.size()) throw new IllegalArgumentException("Invalid history level");
        if(level>=AggregationResolution.PROMOTION_SOURCES.size()) return new Promotion(0,false,0,0);
        var progress=repository.lockProgress().snapshot();
        if(!history.ready() || progress.completeThrough()==0 || progress.cursor()<progress.boundary()) return new Promotion(0, false, 0, 0);
        now=Math.min(now,progress.completeThrough());
        long age=settings.number("retain"+AggregationResolution.MINUTES.get(level))*86_400_000L;
        // With an equal replay and retention window, keep one extra minute:
        // new arrivals accepted after the raw boundary cannot reach the marked range.
        if(level==0) {
            age=Math.max(age, settings.number("replay")*3_600_000L+MINUTE);
            long cutoff=Math.max(AggregationResolution.floor(Math.max(0L,now-age),120000L),history.frozenMinuteFrom());
            if(cutoff<=history.watermarks().getOrDefault(MINUTE,0L)) return new Promotion(0, false, 0, 0);
            // Coordinate with ingestion if its replay settings changed since the captured boundary.
            // A newly accepted raw record must never be stranded behind the minute mark.
            repository.lockIngestion();
            if(Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ping_sample WHERE id>? AND measured_at<?)",
                Boolean.class,progress.rawCursor(),cutoff))) return new Promotion(0, false, 0, 0);
        }
        var result=history.promote(level,Math.max(0L,now-age),settings.number("batch"));
        return new Promotion(result.pending(), result.advanced(), result.destinationRows(), result.sourceRows());
    }

    /** Delete at most X marked summary rows across all resolutions. */
    @Transactional
    public int deleteMarkedHistory(int limit) {
        if(limit<1 || limit>10000) throw new IllegalArgumentException("Invalid cleanup batch");
        if(!history.ready()) return 0;
        // Serialize cleanup with late-minute ownership and final source retirement.
        repository.lockProgress();
        return history.deleteMarked(limit);
    }

    public Map<Key, Summary> totals(long from, long to, List<Host> hosts) {
        if (hosts.isEmpty()) {
            return Map.of();
        }
        var result = new HashMap<Key, Summary>();
        for (Summary summary : minuteSummaries(from,to,hosts,false)) {
            result.put(summary.key(), summary);
        }
        return result;
    }

    public Map<Long, Summary> series(long from, long to, List<Host> hosts) {
        if (hosts.isEmpty()) {
            return Map.of();
        }
        var result = new HashMap<Long, Summary>();
        for (Summary summary : minuteSummaries(from,to,hosts,true)) {
            result.put(summary.minute(), summary);
        }
        return result;
    }

    public record HistoricalResult(Map<Key, Summary> totals, long validHostMinutes) {}
    public HistoricalResult historicalTotals(long from, long to, List<Host> hosts, boolean accelerated) {
        var result = history.totals(from, to, hosts, accelerated);
        return new HistoricalResult(result.totals(), result.validHostMinutes());
    }
    public record HistoricalBucket(int index, Summary summary, long validHostMinutes) {}
    public List<HistoricalBucket> historicalBuckets(
        List<br.com.scriptping.availability.AvailabilityPeriod.Interval> intervals,
        List<Host> hosts, boolean accelerated) {
        return history.buckets(intervals, hosts, accelerated);
    }
    public void visitHistoricalBuckets(List<br.com.scriptping.availability.AvailabilityPeriod.Interval> intervals,
        List<Host> hosts, boolean accelerated, java.util.function.Consumer<HistoricalBucket> consumer) {
        history.visitBuckets(intervals, hosts, accelerated, consumer);
    }

    public Map<Key, Long> earliestByHost(List<Host> hosts) { return history.earliestByHost(hosts); }

    public boolean historyReady() { return history.ready(); }
    public long earliest(List<Host> hosts, long fallback) { return history.earliest(hosts, fallback); }

    private List<Summary> minuteSummaries(long from,long to,List<Host> hosts,boolean series) {
        var keys=hosts.stream().map(h -> new Key(h.id(),h.ip())).distinct().toList();
        var args=new ArrayList<Object>();
        args.add(Math.max(from,history.watermarks().getOrDefault(MINUTE,0L)));
        args.add(to);
        keys.forEach(k -> { args.add(k.host()); args.add(k.target()); });
        String columns=series?"'','',bucket_at":"host_id,target,CAST(0 AS BIGINT)";
        return jdbc.query("SELECT "+columns+",SUM(total_pings),SUM(healthy),SUM(degraded),SUM(lost),"
            +"SUM(errors),SUM(latency_sum),MAX(last_sample_at) FROM ping_aggregate_history WHERE resolution=60000"
            +" AND bucket_at>=? AND bucket_at<? AND (host_id,target) IN ("
            +String.join(",",Collections.nCopies(keys.size(),"(?,?)"))+") GROUP BY "
            +(series?"bucket_at":"host_id,target"),(rs,n) -> new Summary(rs.getString(1),rs.getString(2),rs.getLong(3),
            rs.getLong(4),rs.getLong(5),rs.getLong(6),rs.getLong(7),rs.getLong(8),rs.getDouble(9),rs.getLong(10)),
            args.toArray());
    }

    private static long minuteAt(long timestamp) {
        return Math.floorDiv(timestamp, MINUTE) * MINUTE;
    }

    private static Summary summarize(PingSample sample, long minute) {
        byte outcome = sample.outcome();
        double latency = outcome == PingSample.SUCCESS ? sample.latency() : 0;
        return new Summary(sample.hostId(), sample.target(), minute, 1,
            outcome == PingSample.SUCCESS && latency <= sample.latencyLimit() ? 1 : 0,
            outcome == PingSample.SUCCESS && latency > sample.latencyLimit() ? 1 : 0,
            outcome == PingSample.LOSS ? 1 : 0,
            outcome == PingSample.ERROR ? 1 : 0,
            latency, sample.measuredAt());
    }

    public static Summary combine(Summary left, Summary right) {
        return new Summary(left.host(), left.target(), left.minute(),
            left.total() + right.total(), left.healthy() + right.healthy(),
            left.degraded() + right.degraded(), left.lost() + right.lost(),
            left.errors() + right.errors(), left.sum() + right.sum(), Math.max(left.last(), right.last()));
    }
}
