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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import br.com.scriptping.availability.AvailabilitySettings.Values;
import java.util.function.Supplier;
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

    private final PlatformTransactionManager transactions;

    public MinuteAggregationService(MinuteAggregationRepository repository, org.springframework.jdbc.core.JdbcTemplate jdbc,
                                    PlatformTransactionManager transactions) {
        this.transactions=transactions;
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
        var extremes = new HashMap<AggregateKey, double[]>();
        for (PingSample sample : samples) {
            if (sample.hostId().startsWith(br.com.scriptping.ingestion.ClientPingSessions.PREFIX)) continue;
            long minute = minuteAt(sample.measuredAt());
            var key = new AggregateKey(new HostTarget(sample.hostId(), sample.target()), MINUTE, minute);
            if (sample.outcome() == PingSample.SUCCESS) {
                var range = extremes.computeIfAbsent(key,
                    ignored -> new double[]{sample.latency(), sample.latency()});
                range[0] = Math.min(range[0], sample.latency());
                range[1] = Math.max(range[1], sample.latency());
            }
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
                var range=extremes.get(key);
                Double min=range==null?null:range[0], max=range==null?null:range[1];
                legacyUpdates.add(new Object[]{min,min,max,max,contribution.total(),contribution.healthy(),contribution.degraded(),
                    contribution.lost(),contribution.errors(),contribution.sum(),contribution.last(),
                    key.endpoint().host(),key.endpoint().target(),key.bucketAt()});
            } else if (stored == null) {
                additions.add(new PingAggregate(key, contribution, extremes.get(key)));
            } else {
                stored.setSummary(combine(stored.snapshot(), contribution), extremes.get(key));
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
            UPDATE ping_minute SET
                latency_min=CASE WHEN healthy+degraded=0 THEN ? WHEN latency_min IS NULL THEN NULL ELSE LEAST(latency_min,COALESCE(?,latency_min)) END,
                latency_max=CASE WHEN healthy+degraded=0 THEN ? WHEN latency_max IS NULL THEN NULL ELSE GREATEST(latency_max,COALESCE(?,latency_max)) END,
                total_pings=total_pings+?,healthy=healthy+?,degraded=degraded+?,
                lost=lost+?,errors=errors+?,latency_sum=latency_sum+?,last_sample_at=GREATEST(last_sample_at,?)
            WHERE host_id=? AND target=? AND minute_at=?
            """,legacyUpdates);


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
    private <T> T bounded(AggregationCycle cycle, Supplier<T> work) {
        var tx=new TransactionTemplate(transactions);
        tx.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setTimeout(cycle.transactionSeconds());
        return tx.execute(status -> {
            if (Boolean.TRUE.equals(jdbc.execute((ConnectionCallback<Boolean>) c ->
                    "PostgreSQL".equals(c.getMetaData().getDatabaseProductName())))) {
                jdbc.execute("SET LOCAL lock_timeout = '"+cycle.lockMs()+"ms'");
                jdbc.execute("SET LOCAL statement_timeout = '"+cycle.querySeconds()+"s'");
                jdbc.execute("SET LOCAL transaction_timeout = '"+cycle.transactionSeconds()+"s'");
            }
            return work.get();
        });
    }

    record RawTarget(long boundary,long reference) {}

    RawTarget capture(AggregationCycle cycle,long now) {
        return bounded(cycle,()->{
            repository.lockIngestion();
            var saved=jdbc.query("SELECT through_id,reference_at FROM ping_raw_target WHERE id=1",
                (rs,n)->new RawTarget(rs.getLong(1),rs.getLong(2)));
            if (!saved.isEmpty()) return saved.getFirst();
            long boundary=legacyBoundary();
            jdbc.update("INSERT INTO ping_raw_target(id,through_id,reference_at) VALUES(1,?,?)",boundary,now);
            return new RawTarget(boundary,now);
        });
    }

    Batch rawBatch(AggregationCycle cycle,RawTarget target,int limit) {
        return bounded(cycle,()->{
            var batch=aggregate(target.boundary(),limit,target.reference());
            if (batch.cursor()>=target.boundary())
                jdbc.update("DELETE FROM ping_raw_target WHERE id=1 AND through_id=? AND reference_at=?",
                    target.boundary(),target.reference());
            return batch;
        });
    }

    public Long historyEdge(long resolution,long from,long to,boolean reverse) {
        return history.edge(resolution,from,to,reverse);
    }

    public int promoteHistory(Values settings,long now,int level) {
        return promoteHistoryDetailed(settings, now, level).pending();
    }

    public Promotion promoteHistoryDetailed(Values settings,long now,int level) {
        if (level<0 || level>=AggregationResolution.READABLE_MINUTES.size()) throw new IllegalArgumentException("Invalid history level");
        if (level>=AggregationResolution.PROMOTION_SOURCES.size()) return new Promotion(0,false,0,0);
        var cycle=AggregationCycle.of(settings,AggregationResolution.MINUTES.get(level+1));
        return promoteBatch(settings,now,cycle,Math.min(settings.number("batch"),cycle.batch()));
    }

    Promotion promoteBatch(Values settings,long now,AggregationCycle cycle,int limit) {
        int level=AggregationResolution.MINUTES.indexOf(cycle.minutes())-1;
        var progress=progress();
        if (!history.ready() || progress.completeThrough()==0 || progress.cursor()<progress.boundary())
            return new Promotion(0,false,0,0);
        long age=settings.number("retain"+cycle.source())*86_400_000L;
        if (level==0) age=Math.max(age,settings.number("replay")*3_600_000L+MINUTE);
        long desired=Math.max(0,Math.min(now,progress.completeThrough())-age);
        var window=bounded(cycle,()->history.plan(level,desired,cycle.windowMinutes()));
        if (window==null) return new Promotion(0,false,0,0);
        if (!window.reserved()) {
            // Do all potentially expensive reads before taking the ingestion guard.
            long checked=level==0?bounded(cycle,()->{
                long last=legacyBoundary();
                if (last>progress.rawCursor() && Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS(SELECT 1 FROM ping_sample WHERE id>? AND id<=? AND measured_at<?)",
                    Boolean.class,progress.rawCursor(),last,window.through()))) return -1L;
                return last;
            }):0L;
            if (checked<0) return new Promotion(1,false,0,0);
            boolean reserved=bounded(cycle,()->{
                var current=repository.lockProgress().snapshot();
                if (current.rawCursor()!=progress.rawCursor() || history.watermarks().getOrDefault(window.source(),0L)!=window.published())
                    return false;
                if (level==0) {
                    repository.lockIngestion();
                    if (legacyBoundary()!=checked) return false;
                }
                history.reserve(window);
                return true;
            });
            if (!reserved) return new Promotion(1,false,0,0);
        }
        // Only the per-resolution cursor is locked while reading and writing the actual batch.
        var result=bounded(cycle,()->history.promote(level,window,limit));
        return new Promotion(result.pending(),result.advanced(),result.destinationRows(),result.sourceRows());
    }

    /** Delete at most X marked summary rows across all resolutions. */
    @Transactional
    public int deleteMarkedHistory(int limit) { return deleteMarkedHistoryDetail(limit).total(); }

    public record CleanupResult(int aggregate, int minute, int rollup) {
        public int total() { return aggregate+minute+rollup; }
    }

    @Transactional
    public CleanupResult deleteMarkedHistoryDetail(int limit) {
        if(limit<1 || limit>10000) throw new IllegalArgumentException("Invalid cleanup batch");
        if(!history.ready()) return new CleanupResult(0,0,0);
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
