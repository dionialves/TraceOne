package br.com.scriptping.aggregation;

import jakarta.annotation.PostConstruct;
import java.util.List;
import java.util.ArrayList;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
@DependsOnDatabaseInitialization
public class AggregationExecutionStore {
    public static final int RETAINED_CYCLES = 1000;
    private final JdbcTemplate jdbc;

    public AggregationExecutionStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public record Execution(long id, long startedAt, Long finishedAt, String status, String phase,
                            Integer resolutionMinutes, long rawBatches, long rawPings, long minuteSummaries,
                            long historyBatches, long historyRows, Long rawCursor, Long rawBoundary, String error,
                            Integer destinationMinutes, long sourceRows, Integer effectiveBatch, int retries,
                            Long referenceAt, Long cursorAt, Long throughAt) {}

    public record Stage(int sourceMinutes, Integer destinationMinutes, Long startedAt, Long finishedAt,
                        String status, long batches, long sourceRows, long destinationRows) {}

    private static final RowMapper<Stage> STAGE_MAPPER = (rs,n) -> {
        int source = rs.getInt("source_minutes");
        int next = source == 0 ? 0 : AggregationResolution.MINUTES.indexOf(source) + 1;
        Integer destination = next < AggregationResolution.MINUTES.size() ? AggregationResolution.MINUTES.get(next) : null;
        return new Stage(source, destination, rs.getObject("started_at", Long.class),
            rs.getObject("finished_at", Long.class), rs.getString("status"), rs.getLong("batches"),
            rs.getLong("source_rows"), rs.getLong("destination_rows"));
    };

    private static final RowMapper<Execution> MAPPER = (rs, n) -> new Execution(
        rs.getLong("id"), rs.getLong("started_at"), rs.getObject("finished_at", Long.class),
        rs.getString("status"), rs.getString("phase"), rs.getObject("resolution_minutes", Integer.class),
        rs.getLong("raw_batches"), rs.getLong("raw_pings"), rs.getLong("minute_summaries"),
        rs.getLong("history_batches"), rs.getLong("history_rows"), rs.getObject("raw_cursor", Long.class),
        rs.getObject("raw_boundary", Long.class), rs.getString("error"),rs.getObject("destination_minutes",Integer.class),
        rs.getLong("source_rows"),rs.getObject("effective_batch",Integer.class),rs.getInt("retries"),
        rs.getObject("reference_at",Long.class),rs.getObject("cursor_at",Long.class),rs.getObject("through_at",Long.class));

    @PostConstruct
    void recover() {
        jdbc.update("UPDATE ping_aggregation_execution_stage SET status='INTERRUPTED' WHERE status='RUNNING'");
        jdbc.update("UPDATE ping_aggregation_execution_stage SET status='NOT_RUN' WHERE status='WAITING'");
        jdbc.update("UPDATE ping_aggregation_execution SET status='INTERRUPTED' WHERE status='RUNNING'");
    }

    @Transactional
    public long begin(long time, AggregationCycle cycle,int batchSize) {
        var key=new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var stmt=connection.prepareStatement("""
                INSERT INTO ping_aggregation_execution(started_at,status,phase,resolution_minutes,destination_minutes,effective_batch)
                VALUES(?,'RUNNING',?,?,?,?)
                """,new String[]{"id"});
            stmt.setLong(1,time);
            stmt.setString(2,cycle.source()==0?"RAW":"HISTORY");
            stmt.setInt(3,cycle.source());
            stmt.setInt(4,cycle.minutes());
            stmt.setInt(5,batchSize);
            return stmt;
        },key);
        long id=key.getKey().longValue();
        jdbc.update("""
            INSERT INTO ping_aggregation_execution_stage(execution_id,source_minutes,started_at,status)
            VALUES(?,?,?,'RUNNING')
            """,id,cycle.source(),time);
        return id;
    }

    public void retry(long id,int batch,String reason) {
        jdbc.update("UPDATE ping_aggregation_execution SET effective_batch=?,retries=retries+1,error=? WHERE id=?",batch,reason,id);
    }

    public void capture(long id,MinuteAggregationService.RawTarget target) {
        jdbc.update("UPDATE ping_aggregation_execution SET raw_boundary=?,reference_at=? WHERE id=?",
            target.boundary(),target.reference(),id);
    }

    public Execution latestFor(int minutes) {
        return jdbc.query("SELECT * FROM ping_aggregation_execution WHERE destination_minutes=? ORDER BY id DESC LIMIT 1",
            MAPPER,minutes).stream().findFirst().orElse(null);
    }

    @Transactional
    public long start(long time) {
        var key = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var stmt = connection.prepareStatement(
                "INSERT INTO ping_aggregation_execution(started_at,status,phase) VALUES (?,'RUNNING','RAW')",
                new String[]{"id"});
            stmt.setLong(1, time);
            return stmt;
        }, key);
        long id = key.getKey().longValue();
        jdbc.update("""
            INSERT INTO ping_aggregation_execution_stage(execution_id,source_minutes,started_at,status)
            VALUES(?,0,?,'RUNNING')
            """, id, time);
        var waiting = new ArrayList<Object[]>();
        for (int minutes : AggregationResolution.PROMOTION_SOURCES) waiting.add(new Object[]{id, minutes});
        jdbc.batchUpdate("""
            INSERT INTO ping_aggregation_execution_stage(execution_id,source_minutes,status)
            VALUES(?,?,'WAITING')
            """, waiting);
        return id;
    }

    @Transactional
    public void raw(long id, MinuteAggregationService.Batch batch) {
        jdbc.update("""
            UPDATE ping_aggregation_execution SET raw_batches=raw_batches+1, raw_pings=raw_pings+?,
                minute_summaries=minute_summaries+?, source_rows=source_rows+?, raw_cursor=?, raw_boundary=? WHERE id=?
            """, batch.rows(), batch.summaries(), batch.rows(), batch.cursor(), batch.boundary(), id);
        stageProgress(id, 0, 1, batch.rows(), batch.summaries());
    }

    @Transactional
    public void history(long id, int minutes, MinuteAggregationService.Promotion result) {
        jdbc.update("""
            UPDATE ping_aggregation_execution SET phase='HISTORY', resolution_minutes=?,
                history_batches=history_batches+?, history_rows=history_rows+?, source_rows=source_rows+?,
                cursor_at=COALESCE((SELECT cursor_at FROM ping_history_promotion WHERE resolution=?),
                    (SELECT retained_from FROM ping_history_retention WHERE resolution=?)),
                through_at=COALESCE((SELECT through_at FROM ping_history_promotion WHERE resolution=?),
                    (SELECT retained_from FROM ping_history_retention WHERE resolution=?)) WHERE id=?
            """, minutes, result.sourceRows() > 0 ? 1 : 0, result.destinationRows(),result.sourceRows(),
            minutes*60000L,minutes*60000L,minutes*60000L,minutes*60000L,id);
        stageProgress(id, minutes, result.sourceRows() > 0 ? 1 : 0, result.sourceRows(), result.destinationRows());
    }

    private void stageProgress(long id, int minutes, int batches, long sourceRows, long destinationRows) {
        jdbc.update("""
            UPDATE ping_aggregation_execution_stage SET batches=batches+?, source_rows=source_rows+?,
                destination_rows=destination_rows+? WHERE execution_id=? AND source_minutes=?
            """, batches, sourceRows, destinationRows, id, minutes);
    }

    @Transactional
    public void phase(long id, int minutes) {
        jdbc.update("UPDATE ping_aggregation_execution SET phase='HISTORY', resolution_minutes=? WHERE id=?", minutes, id);
        jdbc.update("""
            UPDATE ping_aggregation_execution_stage SET started_at=?,status='RUNNING'
            WHERE execution_id=? AND source_minutes=? AND status='WAITING'
            """, System.currentTimeMillis(), id, minutes);
    }

    public void finishStage(long id, int minutes, String status) {
        jdbc.update("""
            UPDATE ping_aggregation_execution_stage SET finished_at=?,
                status=CASE WHEN ?='COMPLETED' AND source_rows=0 THEN 'NO_DATA' ELSE ? END
            WHERE execution_id=? AND source_minutes=? AND status='RUNNING'
            """, System.currentTimeMillis(), status, status, id, minutes);
    }

    @Transactional
    public void finish(long id, String status, String error) {
        long now = System.currentTimeMillis();
        jdbc.update("""
            UPDATE ping_aggregation_execution_stage SET status=?,finished_at=?
            WHERE execution_id=? AND status='RUNNING'
            """, "COMPLETED".equals(status) ? "INTERRUPTED" : status, now, id);
        jdbc.update("""
            UPDATE ping_aggregation_execution_stage SET status='NOT_RUN'
            WHERE execution_id=? AND status='WAITING'
            """, id);
        jdbc.update("UPDATE ping_aggregation_execution SET finished_at=?,status=?,error=? WHERE id=?",
            now, status, error, id);
        jdbc.update("""
            DELETE FROM ping_aggregation_execution WHERE id IN (
                SELECT id FROM ping_aggregation_execution ORDER BY id DESC OFFSET ?
            )
            """, RETAINED_CYCLES);
    }

    public List<Execution> recent(int page, int size) {
        return jdbc.query("SELECT * FROM ping_aggregation_execution ORDER BY id DESC LIMIT ? OFFSET ?",
            MAPPER, size, (page-1) * size);
    }

    public int count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregation_execution", Integer.class);
    }

    public Execution find(long id) {
        return jdbc.query("SELECT * FROM ping_aggregation_execution WHERE id=?", MAPPER, id)
            .stream().findFirst().orElse(null);
    }

    public List<Stage> stages(long id) {
        return jdbc.query("SELECT * FROM ping_aggregation_execution_stage WHERE execution_id=? AND source_minutes<? ORDER BY source_minutes",
            STAGE_MAPPER, id, AggregationResolution.MINUTES.getLast());
    }

    public Execution latest() {
        return recent(1, 1).stream().findFirst().orElse(null);
    }
}
