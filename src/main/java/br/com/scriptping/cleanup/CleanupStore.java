package br.com.scriptping.cleanup;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class CleanupStore {
    private final JdbcTemplate shared;

    public CleanupStore(JdbcTemplate shared) {
        this.shared = shared;
    }

    private JdbcTemplate timed(int timeout) {
        var jdbc = new JdbcTemplate(shared.getDataSource());
        jdbc.setQueryTimeout(timeout);
        return jdbc;
    }

    record Sweep(long floor, long position, long boundary, boolean active) {}
    record Step(long position, long boundary, int deleted, boolean complete) {}

    private Sweep lock(JdbcTemplate jdbc) {
        return jdbc.queryForObject("""
            SELECT floor_id, scan_id, boundary_id, active
            FROM ping_raw_cleanup_progress WHERE id=1 FOR UPDATE
            """, (rs, n) -> new Sweep(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getBoolean(4)));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Sweep begin(int timeout) {
        var jdbc = timed(timeout);
        var sweep = lock(jdbc);
        if (sweep.active()) return sweep;
        // Read the committed cursor without taking the aggregation/ingestion lock.
        long boundary = jdbc.queryForObject(
            "SELECT raw_cursor_id FROM ping_aggregation_progress WHERE id=1", Long.class);
        long floor = Math.min(sweep.floor(), boundary);
        jdbc.update("""
            UPDATE ping_raw_cleanup_progress SET floor_id=?, scan_id=?, boundary_id=?, active=? WHERE id=1
            """, floor, floor, boundary, floor < boundary);
        return new Sweep(floor, floor, boundary, floor < boundary);
    }

    /** Scan a bounded ID interval; deletion and durable progress commit together. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Step step(long cutoff, int window, int limit, int timeout) {
        var jdbc = timed(timeout);
        var sweep = lock(jdbc);
        if (!sweep.active()) return new Step(sweep.position(), sweep.boundary(), 0, true);
        long end = sweep.position() + Math.min(window, sweep.boundary() - sweep.position());
        // LIMIT inside the ID range prevents the optimizer from pushing the time predicate
        // into an unbounded scan from the oldest entry of the timestamp index.
        List<Long> ids = jdbc.queryForList("""
            SELECT id FROM (
                SELECT id, measured_at FROM ping_sample
                WHERE id > ? AND id <= ? ORDER BY id LIMIT ?
            ) bounded WHERE measured_at < ? ORDER BY id LIMIT ?
            """, Long.class, sweep.position(), end, window, cutoff, limit);
        int deleted = ids.isEmpty() ? 0 : new NamedParameterJdbcTemplate(jdbc).update(
            "DELETE FROM ping_sample WHERE id IN (:ids) AND measured_at < :cutoff",
            Map.of("ids", ids, "cutoff", cutoff));
        long next = ids.size() == limit ? ids.getLast() : end;
        long floor = sweep.floor();
        if (floor == sweep.position()) {
            // Only discard a prefix proven empty: a young sample may become eligible next cycle.
            List<Long> remaining = jdbc.queryForList("""
                SELECT id FROM ping_sample WHERE id > ? AND id <= ? ORDER BY id LIMIT 1
                """, Long.class, floor, next);
            floor = remaining.isEmpty() ? next : remaining.getFirst() - 1;
        }
        boolean complete = next == sweep.boundary();
        jdbc.update("""
            UPDATE ping_raw_cleanup_progress SET floor_id=?, scan_id=?, active=? WHERE id=1
            """, floor, next, !complete);
        return new Step(next, sweep.boundary(), deleted, complete);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int deleteReceipts(long cutoff, int limit, int timeout) {
        return timed(timeout).update("""
            DELETE FROM collector_batch WHERE (collector_id, batch_id) IN (
                SELECT collector_id, batch_id FROM collector_batch WHERE committed_at < ?
                ORDER BY committed_at, collector_id, batch_id LIMIT ?)
            """, cutoff, limit);
    }
}
