package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.aggregation.MinuteAggregationService.HistoricalBucket;
import br.com.scriptping.aggregation.MinuteAggregationService.Summary;
import br.com.scriptping.zabbix.Host;
import java.util.*;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Reuse complete, disjoint published trend cells inside an explicit historical range. */
@Service
public class HistoricalIndicatorReader {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("routiva.indicators");
    private final JdbcTemplate db;
    private final MinuteAggregationService history;
    private final IndicatorProjection projection;

    public HistoricalIndicatorReader(JdbcTemplate db, MinuteAggregationService history, IndicatorProjection projection) {
        this.db = db;
        this.history = history;
        this.projection = projection;
    }

    record Cell(int period, long from, long to) {}
    record Piece(int index, long from, long to) {}
    record SelectedCell(int index, long at) {}
    record Plan(Map<Integer, List<SelectedCell>> published, List<Piece> missing) {}

    Plan plan(List<AvailabilityPeriod.Interval> intervals) {
        var candidates = new TreeMap<Long, List<Cell>>();
        var state = projection.state(false);
        if (!intervals.isEmpty() && state.through() > 0 && history.historyReady()) {
            long start = intervals.getFirst().from(), end = intervals.getLast().to();
            // Pending late corrections invalidate only cells that contain them. Bound
            // the probe; a larger backlog conservatively falls back to retained history.
            var pending = db.queryForList("SELECT bucket_at FROM indicator_late WHERE bucket_at>=? AND bucket_at<? LIMIT 1001",
                Long.class, start, end);
            if (pending.size() <= 1000) {
                var dirty = new TreeSet<>(pending);
                var layout = history.historyLayout();
                var windows = new HashMap<Integer, Long>();
                db.query("SELECT period_minutes,start_at FROM indicator_window", rs -> {
                    windows.put(rs.getInt(1), rs.getLong(2));
                });
                for (var period : IndicatorProjection.PERIODS) {
                    if (!windows.containsKey(period.minutes())) continue;
                    long from = Math.max(start, Math.max(state.loadedFrom(), windows.get(period.minutes())));
                    long to = Math.min(end, state.through());
                    if (from >= to) continue;
                    for (var cell : period.intervals(from, to)) {
                        // Never use a clipped rolling-window edge, partially loaded cell,
                        // or a cell cutting across an indivisible retained history block.
                        Long correction = dirty.ceiling(cell.from());
                        if (cell.partial() || layout.start(cell.from()) != cell.from()
                            || layout.start(cell.to()) != cell.to()
                            || (correction != null && correction < cell.to())) continue;
                        candidates.computeIfAbsent(cell.from(), k -> new ArrayList<>())
                            .add(new Cell(period.minutes(), cell.from(), cell.to()));
                    }
                }
            }
        }
        candidates.values().forEach(cells -> cells.sort(Comparator.comparingLong(Cell::to).reversed()
            .thenComparingInt(Cell::period)));
        var published = new LinkedHashMap<Integer, List<SelectedCell>>();
        var missing = new ArrayList<Piece>();
        for (int i = 0; i < intervals.size(); i++) {
            var interval = intervals.get(i);
            long at = interval.from();
            while (at < interval.to()) {
                long cursor = at;
                var cell = candidates.getOrDefault(at, List.of()).stream()
                    .filter(c -> c.to() <= interval.to()).findFirst().orElse(null);
                if (cell != null) {
                    published.computeIfAbsent(cell.period(), k -> new ArrayList<>()).add(new SelectedCell(i, at));
                    at = cell.to();
                } else {
                    // Skip directly to the next usable cell, not one minute at a time.
                    var next = candidates.higherEntry(at);
                    while (next != null && next.getKey() < interval.to()
                        && next.getValue().stream().noneMatch(c -> c.to() <= interval.to())) {
                        next = candidates.higherEntry(next.getKey());
                    }
                    at = next == null ? interval.to() : Math.min(interval.to(), next.getKey());
                    missing.add(new Piece(i, cursor, at));
                }
            }
        }
        return new Plan(published, missing);
    }

    /** Called inside the historical read-only repeatable-read transaction. */
    void visit(List<AvailabilityPeriod.Interval> intervals, List<Host> hosts, Consumer<HistoricalBucket> consumer) {
        if (hosts.isEmpty() || intervals.isEmpty()) return;
        long started = System.nanoTime();
        var plan = plan(intervals);
        var keys = hosts.stream().map(h -> new MinuteAggregationService.Key(h.id(), h.ip())).distinct().toList();
        for (var entry : plan.published().entrySet()) {
            var cells = entry.getValue();
            // Bound SQL size and bind both the bucket mapping and the host selection.
            for (int start = 0; start < cells.size(); start += 500) {
                var part = cells.subList(start, Math.min(start + 500, cells.size()));
                var args = new ArrayList<Object>();
                part.forEach(cell -> { args.add(cell.at()); args.add(cell.index()); });
                args.add(entry.getKey());
                keys.forEach(key -> { args.add(key.host()); args.add(key.target()); });
                var values = String.join(",", Collections.nCopies(part.size(), "(CAST(? AS BIGINT),CAST(? AS INTEGER))"));
                var filter = String.join(",", Collections.nCopies(keys.size(), "(?,?)"));
                String sql = "SELECT mapped.interval_id,t.host_id,t.target,SUM(t.healthy),SUM(t.degraded),"
                    + "SUM(t.lost),SUM(t.errors),SUM(t.latency_sum),MAX(t.last_sample_at),SUM(t.valid_minutes) "
                    + "FROM ping_trend t JOIN (VALUES " + values + ") mapped(bucket_at,interval_id) ON t.bucket_at=mapped.bucket_at "
                    + "WHERE t.period_minutes=? AND (t.host_id,t.target) IN (VALUES " + filter + ") "
                    + "GROUP BY mapped.interval_id,t.host_id,t.target";
                db.query(connection -> {
                    var statement = connection.prepareStatement(sql);
                    statement.setFetchSize(2048);
                    for (int i = 0; i < args.size(); i++) statement.setObject(i + 1, args.get(i));
                    return statement;
                }, rs -> {
                    long h = rs.getLong(4), d = rs.getLong(5), lost = rs.getLong(6), errors = rs.getLong(7);
                    var summary = new Summary(rs.getString(2), rs.getString(3), 0, h+d+lost+errors,
                        h,d,lost,errors,rs.getDouble(8),rs.getLong(9));
                    consumer.accept(new HistoricalBucket(rs.getInt(1), summary, rs.getLong(10)));
                });
            }
        }
        if (!plan.missing().isEmpty()) {
            var missing = plan.missing();
            var gaps = missing.stream().map(p -> new AvailabilityPeriod.Interval(p.from(), p.to(), true)).toList();
            history.visitHistoricalBuckets(gaps, hosts, history.historyReady(), bucket -> consumer.accept(
                new HistoricalBucket(missing.get(bucket.index()).index(), bucket.summary(), bucket.validHostMinutes())));
        }
        LOG.info("event=HISTORICAL_INDICATOR_QUERY hosts={} chart_intervals={} reused_cells={} history_segments={} duration_ms={}",
            hosts.size(), intervals.size(), plan.published().values().stream().mapToInt(List::size).sum(),
            plan.missing().size(), (System.nanoTime()-started)/1_000_000);
    }
}
