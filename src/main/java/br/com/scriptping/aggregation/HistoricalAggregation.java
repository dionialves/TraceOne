package br.com.scriptping.aggregation;

import br.com.scriptping.zabbix.Host;
import br.com.scriptping.aggregation.MinuteAggregationService.Key;
import br.com.scriptping.aggregation.MinuteAggregationService.Summary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/** Promotes durable history one level at a time, with transactional deletion marks. */
final class HistoricalAggregation {
    private static final List<Long> RESOLUTIONS = AggregationResolution.MILLIS;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger("routiva.indicators");
    private final JdbcTemplate jdbc;
    private final LegacyAggregateMigration legacy;

    HistoricalAggregation(JdbcTemplate jdbc) { this.jdbc = jdbc; this.legacy = new LegacyAggregateMigration(jdbc); }

    void initialize() {
        if (ready()) return;
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM ping_history_promotion)",Boolean.class)))
            throw new IllegalStateException("Cannot migrate history with an unfinished promotion");
        var cutoffs=watermarks();
        if (!cutoffs.isEmpty()) {
            long minuteFloor=cutoffs.getOrDefault(60_000L,0L);
            if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ping_aggregate_history WHERE resolution<>60000 AND bucket_at<?)", Boolean.class, minuteFloor)))
                throw new IllegalStateException("Cannot migrate parallel history with expired minute records without an explicit recovery migration");
            jdbc.update("DELETE FROM ping_history_retention");
        }
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT NOT EXISTS(SELECT 1 FROM ping_aggregate_history WHERE resolution=60000)
                AND EXISTS(SELECT 1 FROM ping_aggregate_history WHERE resolution<>60000)
            """,Boolean.class)))
            throw new IllegalStateException("Cannot discard legacy rollups without minute history");
        // Older releases materialized duplicate rollups. Minutes are still authoritative
        // when no retention watermark exists; discard only those redundant copies.
        jdbc.update("DELETE FROM ping_aggregate WHERE resolution<>60000");
        legacy.discardRedundantRollups();
        jdbc.update("UPDATE ping_aggregation_progress SET rollups_ready=TRUE, rollup_format=3 WHERE id=1");
        LOG.info("event=HISTORY_CASCADE_INITIALIZED");
    }

    boolean ready() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT rollups_ready AND rollup_format=3 FROM ping_aggregation_progress WHERE id=1", Boolean.class));
    }

    /** The source remains physically present until cleanup, but is no longer
     * visible once its exclusive cutoff and the destination commit together. */
    record Promotion(int pending, boolean advanced, int destinationRows, long sourceRows) {}

    private record Position(long at, String host, String target) {}
    private record Pending(long through, Position cursor) {}
    private record Contribution(Summary summary, long coverage, Double minimum, Double maximum) {
        static Contribution combine(Contribution left, Contribution right) {
            return new Contribution(MinuteAggregationService.combine(left.summary,right.summary),
                left.coverage+right.coverage, extreme(left,right,true), extreme(left,right,false));
        }
        private static Double extreme(Contribution left, Contribution right, boolean min) {
            Double a=min?left.minimum:left.maximum, b=min?right.minimum:right.maximum;
            if ((a==null && left.summary.healthy()+left.summary.degraded()>0)
                || (b==null && right.summary.healthy()+right.summary.degraded()>0)) return null;
            if (a==null) return b;
            if (b==null) return a;
            return min?Math.min(a,b):Math.max(a,b);
        }
        Position position() {
            return new Position(summary.minute(),summary.host(),summary.target());
        }
    }

    private Pending pending(long resolution) {
        return jdbc.query("""
            SELECT through_at,cursor_at,cursor_host,cursor_target FROM ping_history_promotion WHERE resolution=?
            """, (rs,n) -> new Pending(rs.getLong(1), new Position(rs.getLong(2),rs.getString(3),rs.getString(4))),
            resolution).stream().findFirst().orElse(null);
    }

    /** In-progress minutes are already frozen for compaction, but not hidden/deletable yet. */
    long frozenMinuteFrom() {
        return jdbc.queryForObject("""
            SELECT COALESCE(MAX(frontier),0) FROM (
                SELECT retained_from AS frontier FROM ping_history_retention WHERE resolution=60000
                UNION ALL SELECT through_at FROM ping_history_promotion WHERE resolution=60000
            ) marks
            """,Long.class);
    }

    // Probe each physical time index independently. Sorting the UNION of the
    // legacy anti-join and the current table can spill an entire backlog to disk.
    Long edge(long resolution,long from,long to,boolean reverse) {
        var edges=new ArrayList<Long>();
        String order=reverse?" DESC LIMIT 1":" ASC LIMIT 1";
        String range=" WHERE resolution=? AND bucket_at>=? AND bucket_at<? ORDER BY bucket_at"+order;
        edges.addAll(jdbc.queryForList("SELECT bucket_at FROM ping_aggregate"+range,Long.class,resolution,from,to));
        if (resolution==60_000L && legacy.exists("ping_minute"))
            edges.addAll(jdbc.queryForList("SELECT minute_at FROM ping_minute WHERE minute_at>=? AND minute_at<? ORDER BY minute_at"
                +order,Long.class,from,to));
        if (legacy.exists("ping_rollup"))
            edges.addAll(jdbc.queryForList("SELECT bucket_at FROM ping_rollup"+range,Long.class,resolution,from,to));
        return edges.isEmpty()?null:reverse?Collections.max(edges):Collections.min(edges);
    }

    record Window(long source,long published,long start,long through,long desired,boolean reserved) {}

    Window plan(int index,long desired,int windowMinutes) {
        long source=RESOLUTIONS.get(index);
        var cutoffs=watermarks();
        long from=cutoffs.getOrDefault(source,0L);
        if (index>0) desired=Math.min(desired,cutoffs.getOrDefault(RESOLUTIONS.get(index-1),0L));
        long alignment=RESOLUTIONS.get(index+1);
        desired=AggregationResolution.floor(desired,alignment);
        var pending=pending(source);
        if (pending!=null) return new Window(source,from,from,pending.through(),Math.max(desired,pending.through()),true);
        if (desired<=from) return null;
        Long first=edge(source,from,desired,false);
        long start=first==null?desired:Math.max(from,AggregationResolution.floor(first,alignment));
        return new Window(source,from,start,Math.min(desired,start+windowMinutes*60_000L),desired,false);
    }

    void reserve(Window window) {
        // The sentinel precedes the first timestamp, including an empty host ID.
        jdbc.update("""
            INSERT INTO ping_history_promotion(resolution,through_at,cursor_at,cursor_host,cursor_target)
            VALUES(?,?,?,'','')
            """,window.source(),window.through(),window.start()-1);
    }

    Promotion promote(int index,Window window,int batchSize) {
        long source=window.source(), desired=window.desired();
        var locked=jdbc.queryForList("SELECT through_at FROM ping_history_promotion WHERE resolution=? FOR UPDATE",
            Long.class,source);
        if (locked.isEmpty() || locked.getFirst()!=window.through()) return new Promotion(1,false,0,0);
        var pending=pending(source);
        long upper=pending.through();
        long from=Math.max(window.published(),pending.cursor().at());
        var cursor=pending.cursor();
        String range="resolution=? AND bucket_at>=? AND bucket_at<? AND (bucket_at,host_id,target)>(?,?,?)";
        var selectionArgs=List.of(source,from,upper,cursor.at(),cursor.host(),cursor.target(),batchSize+1);
        var rows=jdbc.query("""
            SELECT host_id,target,bucket_at,total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,
                valid_minutes,latency_min,latency_max FROM ping_aggregate_history WHERE
            """+range+" ORDER BY bucket_at,host_id,target LIMIT ?",(rs,n) -> new Contribution(
                new Summary(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getLong(4),rs.getLong(5),
                    rs.getLong(6),rs.getLong(7),rs.getLong(8),rs.getDouble(9),rs.getLong(10)),
                rs.getLong(11),rs.getObject(12,Double.class),rs.getObject(13,Double.class)),selectionArgs.toArray());
        int sourceRows=Math.min(batchSize,rows.size());
        var last=sourceRows==0?null:rows.get(sourceRows-1).position();
        var next=rows.size()>sourceRows?rows.get(sourceRows).position():null;
        long through=upper;
        boolean partial=next!=null;
        int written=0;
        if (last!=null) {
            long target=RESOLUTIONS.get(index+1);
            var boundaries=policyBoundaries();
            var contributions=new LinkedHashMap<Position,Contribution>();
            for (int i=0;i<sourceRows;i++) {
                var row=rows.get(i);
                var summary=row.summary();
                var key=new Position(bucketStart(summary.minute(),target,boundaries),summary.host(),summary.target());
                contributions.merge(key,row,Contribution::combine);
            }
            var grouped=new ArrayList<Object[]>(contributions.size());
            contributions.forEach((key,row) -> {
                var summary=row.summary();
                grouped.add(new Object[]{key.host(),key.target(),target,key.at(),summary.total(),
                    summary.healthy(),summary.degraded(),summary.lost(),summary.errors(),summary.sum(),
                    summary.last(),row.coverage(),row.minimum(),row.maximum()});
            });
            // The destination can be updated across transactions, but the published
            // frontier hides it until the interval is complete.
            // Batch primary-key merges avoid a broad self-join of the history table.
            jdbc.batchUpdate("""
                MERGE INTO ping_aggregate AS d USING (VALUES(
                    CAST(? AS VARCHAR(255)),CAST(? AS VARCHAR(255)),CAST(? AS BIGINT),CAST(? AS BIGINT),
                    CAST(? AS BIGINT),CAST(? AS BIGINT),CAST(? AS BIGINT),CAST(? AS BIGINT),CAST(? AS BIGINT),
                    CAST(? AS DOUBLE PRECISION),CAST(? AS BIGINT),CAST(? AS BIGINT),
                    CAST(? AS DOUBLE PRECISION),CAST(? AS DOUBLE PRECISION)
                )) AS s(host_id,target,resolution,bucket_at,total_pings,healthy,degraded,lost,errors,
                    latency_sum,last_sample_at,valid_minutes,latency_min,latency_max)
                ON d.host_id=s.host_id AND d.target=s.target AND d.resolution=s.resolution AND d.bucket_at=s.bucket_at
                WHEN MATCHED THEN UPDATE SET
                    total_pings=d.total_pings+s.total_pings,healthy=d.healthy+s.healthy,degraded=d.degraded+s.degraded,
                    lost=d.lost+s.lost,errors=d.errors+s.errors,latency_sum=d.latency_sum+s.latency_sum,
                    last_sample_at=GREATEST(d.last_sample_at,s.last_sample_at),valid_minutes=d.valid_minutes+s.valid_minutes,
                    latency_min=CASE WHEN (d.healthy+d.degraded>0 AND d.latency_min IS NULL)
                                      OR (s.healthy+s.degraded>0 AND s.latency_min IS NULL) THEN NULL
                                     WHEN d.latency_min IS NULL THEN s.latency_min
                                     WHEN s.latency_min IS NULL THEN d.latency_min
                                     ELSE LEAST(d.latency_min,s.latency_min) END,
                    latency_max=CASE WHEN (d.healthy+d.degraded>0 AND d.latency_max IS NULL)
                                      OR (s.healthy+s.degraded>0 AND s.latency_max IS NULL) THEN NULL
                                     WHEN d.latency_max IS NULL THEN s.latency_max
                                     WHEN s.latency_max IS NULL THEN d.latency_max
                                     ELSE GREATEST(d.latency_max,s.latency_max) END
                WHEN NOT MATCHED THEN INSERT(host_id,target,resolution,bucket_at,total_pings,healthy,degraded,
                    lost,errors,latency_sum,last_sample_at,valid_minutes,latency_min,latency_max)
                VALUES(s.host_id,s.target,s.resolution,s.bucket_at,s.total_pings,s.healthy,s.degraded,
                    s.lost,s.errors,s.latency_sum,s.last_sample_at,s.valid_minutes,s.latency_min,s.latency_max)
                """,grouped);
            written=grouped.size();
        }
        if (partial) {
            jdbc.update("""
                UPDATE ping_history_promotion SET cursor_at=?,cursor_host=?,cursor_target=? WHERE resolution=?
                """,last.at(),last.host(),last.target(),source);
        } else {
            if (jdbc.update("UPDATE ping_history_retention SET retained_from=? WHERE resolution=?",through,source)==0)
                jdbc.update("INSERT INTO ping_history_retention(resolution,retained_from) VALUES(?,?)",source,through);
            jdbc.update("DELETE FROM ping_history_promotion WHERE resolution=?",source);
        }
        LOG.info("event=HISTORY_CASCADE_PREPARED source_minutes={} marked_through={} batch_through={} partial={} source_rows={} destination_rows={}",
            source/60_000L,partial?from:through,through,partial,sourceRows,written);
        return new Promotion(partial || through<desired?1:0,true,written,sourceRows);
    }

    MinuteAggregationService.CleanupResult deleteMarked(int limit) {
        var cutoffs=watermarks();
        int deleted=0, minutes=0, rollups=0, aggregates=0;
        for (long resolution:AggregationResolution.PROMOTION_SOURCE_MILLIS) {
            if (deleted>=limit) break;
            long cutoff=cutoffs.getOrDefault(resolution,0L);
            if (cutoff<=0) continue;
            // Remove legacy copies first (including any duplicate from an interrupted copy).
            if (resolution==60_000L && legacy.exists("ping_minute")) {
                int count=jdbc.update("""
                    DELETE FROM ping_minute WHERE (host_id,target,minute_at) IN (
                        SELECT host_id,target,minute_at FROM ping_minute
                        WHERE minute_at<? ORDER BY minute_at LIMIT ?
                    )
                    """,cutoff,limit-deleted);
                minutes+=count; deleted+=count;
            }
            if (deleted>=limit) break;
            if (legacy.exists("ping_rollup")) {
                int count=jdbc.update("""
                    DELETE FROM ping_rollup WHERE resolution=? AND (host_id,target,bucket_at) IN (
                        SELECT host_id,target,bucket_at FROM ping_rollup
                        WHERE resolution=? AND bucket_at<? ORDER BY bucket_at LIMIT ?
                    )
                    """,resolution,resolution,cutoff,limit-deleted);
                rollups+=count; deleted+=count;
            }
            if (deleted>=limit) break;
            int count=jdbc.update("""
                DELETE FROM ping_aggregate WHERE resolution=? AND (host_id,target,bucket_at) IN (
                    SELECT host_id,target,bucket_at FROM ping_aggregate
                    WHERE resolution=? AND bucket_at<? ORDER BY bucket_at LIMIT ?
                )
                """,resolution,resolution,cutoff,limit-deleted);
            aggregates+=count; deleted+=count;
        }
        if (deleted==0) legacy.finishEmptySources();
        return new MinuteAggregationService.CleanupResult(aggregates,minutes,rollups);
    }

    record Result(Map<Key, Summary> totals, long validHostMinutes) {}
    Result totals(long from, long to, List<Host> hosts, boolean accelerated) {
        var totals = new HashMap<Key, Summary>();
        long valid = 0;
        if (hosts.isEmpty()) return new Result(totals, 0);
        long[] covered={0};
        visitBuckets(List.of(new br.com.scriptping.availability.AvailabilityPeriod.Interval(from,to,false)),hosts,accelerated,b -> {
            totals.merge(b.summary().key(),b.summary(),MinuteAggregationService::combine);
            covered[0]+=b.validHostMinutes();
        });
        valid=covered[0];
        return new Result(totals, valid);
    }

    record Segment(int index, long from, long to, long resolution) {}

    /** At most one query per resolution used by the requested intervals. */
    List<MinuteAggregationService.HistoricalBucket> buckets(
        List<br.com.scriptping.availability.AvailabilityPeriod.Interval> intervals,
        List<Host> hosts, boolean accelerated) {
        var result = new ArrayList<MinuteAggregationService.HistoricalBucket>();
        visitBuckets(intervals, hosts, accelerated, result::add);
        return result;
    }

    void visitBuckets(List<br.com.scriptping.availability.AvailabilityPeriod.Interval> intervals,
        List<Host> hosts, boolean accelerated,
        java.util.function.Consumer<MinuteAggregationService.HistoricalBucket> consumer) {
        if (hosts.isEmpty() || intervals.isEmpty()) return;
        var segments = new ArrayList<Segment>();
        var cutoffs=readWatermarks();
        var boundaries=policyBoundaries();
        for (int index=0; index<intervals.size(); index++) {
            var interval=intervals.get(index);
            long at=interval.from();
            while (at<interval.to()) {
                int tier=activeTier(at,cutoffs);
                if (tier<0) {
                    at=Math.min(interval.to(),cutoffs.getOrDefault(RESOLUTIONS.getLast(),0L));
                    continue;
                }
                long resolution=RESOLUTIONS.get(tier);
                long upper=tier==0?Long.MAX_VALUE:cutoffs.getOrDefault(RESOLUTIONS.get(tier-1),0L);
                long edge=Math.min(interval.to(),upper);
                if (bucketStart(at,resolution,boundaries)!=at) {
                    at=Math.min(edge,bucketEnd(at,resolution,boundaries));
                    continue;
                }
                long end=bucketStart(edge,resolution,boundaries);
                if (end<=at) { at=edge; continue; }
                var previous=segments.isEmpty()?null:segments.getLast();
                if (previous!=null && previous.index()==index && previous.resolution()==resolution && previous.to()==at)
                    segments.set(segments.size()-1,new Segment(index,previous.from(),end,resolution));
                else segments.add(new Segment(index,at,end,resolution));
                at=end;
            }
        }
        for (long resolution : RESOLUTIONS) {
            var selected = segments.stream().filter(s -> s.resolution() == resolution).toList();
            if (selected.isEmpty()) continue;
            String time = "bucket_at";
            // Boundaries come only from server-generated calendar intervals, never request text.
            String cases = selected.stream().map(s -> " WHEN " + time + ">=" + s.from()
                + " AND " + time + "<" + s.to() + " THEN " + s.index()).collect(java.util.stream.Collectors.joining());
            String ranges = selected.stream().map(s -> "(" + time + ">=" + s.from()
                + " AND " + time + "<" + s.to() + ")").collect(java.util.stream.Collectors.joining(" OR "));
            var args = new ArrayList<Object>();
            String filter = hostFilter(hosts, args);
            String sql = "SELECT interval_id,host_id,target,SUM(total_pings),SUM(healthy),SUM(degraded),"
                + "SUM(lost),SUM(errors),SUM(latency_sum),MAX(last_sample_at),SUM(coverage) FROM ("
                + "SELECT CASE" + cases + " END AS interval_id,host_id,target,total_pings,healthy,degraded,"
                + "lost,errors,latency_sum,last_sample_at,valid_minutes AS coverage FROM ping_aggregate_history"
                + " WHERE " + time + ">=" + selected.stream().mapToLong(Segment::from).min().orElseThrow()
                + " AND " + time + "<" + selected.stream().mapToLong(Segment::to).max().orElseThrow()
                + " AND (" + ranges + ") AND resolution=" + resolution
                + " AND (" + filter + ")) selected GROUP BY interval_id,host_id,target";
            jdbc.query(connection -> {
                var statement = connection.prepareStatement(sql);
                statement.setFetchSize(2048);
                for (int i = 0; i < args.size(); i++) statement.setObject(i + 1, args.get(i));
                return statement;
            }, rs -> {
                var summary = new Summary(rs.getString(2), rs.getString(3), 0, rs.getLong(4),
                    rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getDouble(9), rs.getLong(10));
                consumer.accept(new MinuteAggregationService.HistoricalBucket(rs.getInt(1), summary, rs.getLong(11)));
            });
        }
    }

    Map<Long,Long> watermarks() {
        var map=new HashMap<Long,Long>();
        jdbc.query("SELECT resolution,retained_from FROM ping_history_retention WHERE resolution<>?",rs -> {
            map.put(rs.getLong(1),rs.getLong(2));
        },RESOLUTIONS.getLast());
        return map;
    }

    private Map<Long,Long> readWatermarks() {
        var cutoffs=watermarks();
        if (!cutoffs.isEmpty() && !ready())
            throw new IllegalStateException("Historical migration required before querying retained rollups");
        return cutoffs;
    }

    private NavigableSet<Long> policyBoundaries() {
        var boundaries=new TreeSet<Long>();
        boundaries.add(0L);
        boundaries.addAll(jdbc.queryForList("SELECT valid_from FROM availability_policy_version",Long.class));
        return boundaries;
    }

    // Split at every future grid and policy boundary so non-divisible resolutions
    // can be consolidated exactly without needing the original measurements.
    private static long bucketStart(long time,long size,NavigableSet<Long> boundaries) {
        long start=boundaries.floor(time);
        for (long grid:RESOLUTIONS) if(grid>=size) start=Math.max(start,AggregationResolution.floor(time,grid));
        return start;
    }

    private static long bucketEnd(long time,long size,NavigableSet<Long> boundaries) {
        Long policy=boundaries.higher(time);
        long end=policy==null?Long.MAX_VALUE:policy;
        for (long grid:RESOLUTIONS) if(grid>=size) end=Math.min(end,AggregationResolution.floor(time,grid)+grid);
        return end;
    }

    private static int activeTier(long time,Map<Long,Long> cutoffs) {
        for (int i=0;i<RESOLUTIONS.size();i++)
            if (time>=cutoffs.getOrDefault(RESOLUTIONS.get(i),0L)) return i;
        return -1;
    }

    private static long minimumResolution(long time,Map<Long,Long> cutoffs) {
        int tier=activeTier(time,cutoffs);
        return tier<0?RESOLUTIONS.getLast():RESOLUTIONS.get(tier);
    }

    MinuteAggregationService.HistoryLayout layout() {
        var cutoffs=readWatermarks();
        var tiers=new ArrayList<MinuteAggregationService.HistoryTier>();
        long upper=Long.MAX_VALUE;
        for (long size:RESOLUTIONS) {
            long lower=cutoffs.getOrDefault(size,0L);
            tiers.add(new MinuteAggregationService.HistoryTier(size,lower,upper));
            if (lower==0) break;
            upper=lower;
        }
        var boundaries=policyBoundaries();
        return new MinuteAggregationService.HistoryLayout(List.copyOf(tiers),
            time -> alignedStart(time,cutoffs,boundaries));
    }

    private static long alignedStart(long time,Map<Long,Long> cutoffs,NavigableSet<Long> boundaries) {
        long size=minimumResolution(time,cutoffs);
        return bucketStart(time,size,boundaries)==time ? time : bucketEnd(time,size,boundaries);
    }

    /** Preserve complete retained buckets; never split a coarse bucket or count it twice. */
    List<br.com.scriptping.availability.AvailabilityPeriod.Interval> availableIntervals(
        List<br.com.scriptping.availability.AvailabilityPeriod.Interval> requested) {
        if(requested.isEmpty()) return requested;
        var cutoffs=readWatermarks();
        if(cutoffs.isEmpty()) return requested;
        var boundaries=policyBoundaries();
        var result=new ArrayList<br.com.scriptping.availability.AvailabilityPeriod.Interval>();
        long start=requested.getFirst().from(), end=requested.getLast().to();
        long from=alignedStart(start,cutoffs,boundaries);
        long last=bucketStart(end,minimumResolution(Math.max(0,end-1),cutoffs),boundaries);
        if(last!=end) end=last;
        if(from>=end) return List.of();
        for(var interval:requested) {
            long boundary=Math.min(end,interval.to());
            if(boundary<=from) continue;
            long aligned=boundary==end?end:bucketStart(boundary,minimumResolution(boundary,cutoffs),boundaries);
            if(aligned<=from) continue;
            result.add(new br.com.scriptping.availability.AvailabilityPeriod.Interval(from,aligned,
                interval.partial() || from!=interval.from() || aligned!=interval.to()));
            from=aligned;
            if(from>=end) break;
        }
        return List.copyOf(result);
    }

    private String hostFilter(List<Host> hosts, List<Object> args) {
        var keys = hosts.stream().map(h -> new Key(h.id(), h.ip())).distinct().toList();
        keys.forEach(k -> { args.add(k.host()); args.add(k.target()); });
        return "(host_id,target) IN (" + String.join(",", Collections.nCopies(keys.size(), "(?,?)")) + ")";
    }

    Map<Key, Long> earliestByHost(List<Host> hosts) {
        var result = new HashMap<Key, Long>();
        if (hosts.isEmpty()) return result;
        var args = new ArrayList<Object>();
        var keys = hosts.stream().map(h -> new Key(h.id(), h.ip())).distinct().toList();
        keys.forEach(k -> { args.add(k.host()); args.add(k.target()); });
        String values = String.join(",", Collections.nCopies(keys.size(),
            "(CAST(? AS VARCHAR(255)),CAST(? AS VARCHAR(255)))"));
        var cutoffs=readWatermarks();
        var terms=new ArrayList<String>();
        terms.add("(SELECT MIN(m.bucket_at) FROM ping_aggregate_history m WHERE m.host_id=selected.host_id AND m.target=selected.target AND m.resolution=60000 AND m.bucket_at>="+cutoffs.getOrDefault(60_000L,0L)+")");
        for(int i=1;i<RESOLUTIONS.size();i++) {
            long size=RESOLUTIONS.get(i), lower=cutoffs.getOrDefault(size,0L), upper=cutoffs.getOrDefault(RESOLUTIONS.get(i-1),0L);
            if (lower>=upper) continue;
            terms.add("(SELECT MIN(r.bucket_at) FROM ping_aggregate_history r WHERE r.host_id=selected.host_id AND r.target=selected.target AND r.resolution="+size+" AND r.bucket_at>="+lower+" AND r.bucket_at<"+upper+")");
        }
        jdbc.query("SELECT selected.host_id,selected.target,"+
            (terms.size()==1?terms.getFirst():"LEAST("+String.join(",",terms)+")")+
            " FROM (VALUES "+values+") AS selected(host_id,target)",rs -> {
                Long first=rs.getObject(3,Long.class);
                if(first!=null) result.put(new Key(rs.getString(1),rs.getString(2)),first);
            },args.toArray());
        return Map.copyOf(result);
    }

    long earliest(List<Host> hosts, long fallback) {
        return earliestByHost(hosts).values().stream().mapToLong(Long::longValue).min().orElse(fallback);
    }
}
