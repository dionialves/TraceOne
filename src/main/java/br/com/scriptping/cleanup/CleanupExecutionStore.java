package br.com.scriptping.cleanup;

import jakarta.annotation.PostConstruct;
import java.util.List;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@DependsOnDatabaseInitialization
public class CleanupExecutionStore {
    private final JdbcTemplate jdbc;

    public CleanupExecutionStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Execution(long id, long startedAt, Long finishedAt, String status, String triggerType,
                            String stage, long rawDeleted, long receiptDeleted, long aggregateDeleted,
                            long minuteDeleted, long rollupDeleted, long batches, int retries,
                            Long scanId, Long boundaryId, String error) {}

    private static final RowMapper<Execution> MAPPER = (rs,n) -> new Execution(rs.getLong("id"),
        rs.getLong("started_at"), rs.getObject("finished_at", Long.class), rs.getString("status"),
        rs.getString("trigger_type"), rs.getString("stage"), rs.getLong("raw_deleted"),
        rs.getLong("receipt_deleted"), rs.getLong("aggregate_deleted"), rs.getLong("minute_deleted"),
        rs.getLong("rollup_deleted"), rs.getLong("batches"), rs.getInt("retries"),
        rs.getObject("scan_id", Long.class), rs.getObject("boundary_id", Long.class), rs.getString("error"));

    @PostConstruct
    void recover() {
        jdbc.update("UPDATE ping_cleanup_execution SET status='INTERRUPTED' WHERE status='RUNNING'");
    }

    @Transactional
    public long begin(String trigger) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var stmt = connection.prepareStatement("""
                INSERT INTO ping_cleanup_execution(started_at,status,trigger_type,stage)
                VALUES(?,'RUNNING',?,'RAW')
                """, new String[]{"id"});
            stmt.setLong(1, System.currentTimeMillis());
            stmt.setString(2, trigger);
            return stmt;
        }, key);
        long id = key.getKey().longValue();
        jdbc.update("DELETE FROM ping_cleanup_execution WHERE id IN (SELECT id FROM ping_cleanup_execution ORDER BY id DESC OFFSET 1000)");
        return id;
    }

    public void stage(long id, String stage) {
        jdbc.update("UPDATE ping_cleanup_execution SET stage=? WHERE id=?", stage,id);
    }

    public void raw(long id, int deleted, long scan, long boundary) {
        jdbc.update("""
            UPDATE ping_cleanup_execution SET raw_deleted=raw_deleted+?,batches=batches+1,scan_id=?,boundary_id=? WHERE id=?
            """,deleted,scan,boundary,id);
    }

    public void receipts(long id, int deleted) {
        jdbc.update("UPDATE ping_cleanup_execution SET receipt_deleted=receipt_deleted+?,batches=batches+1 WHERE id=?",deleted,id);
    }

    public void history(long id, int aggregate, int minute, int rollup) {
        jdbc.update("""
            UPDATE ping_cleanup_execution SET aggregate_deleted=aggregate_deleted+?,minute_deleted=minute_deleted+?,
                rollup_deleted=rollup_deleted+?,batches=batches+1 WHERE id=?
            """,aggregate,minute,rollup,id);
    }

    public void retry(long id) {
        jdbc.update("UPDATE ping_cleanup_execution SET retries=retries+1 WHERE id=?",id);
    }

    public void finish(long id, String status, String error) {
        jdbc.update("UPDATE ping_cleanup_execution SET status=?,finished_at=?,error=? WHERE id=?",
            status,System.currentTimeMillis(),error,id);
    }

    public Execution latest() {
        return jdbc.query("SELECT * FROM ping_cleanup_execution ORDER BY id DESC LIMIT 1",MAPPER).stream().findFirst().orElse(null);
    }

    public int count() { return jdbc.queryForObject("SELECT COUNT(*) FROM ping_cleanup_execution",Integer.class); }

    public List<Execution> recent(int page, int size) {
        return jdbc.query("SELECT * FROM ping_cleanup_execution ORDER BY id DESC LIMIT ? OFFSET ?",MAPPER,size,(page-1)*size);
    }
}
