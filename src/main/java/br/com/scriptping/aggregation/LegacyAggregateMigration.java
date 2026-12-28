package br.com.scriptping.aggregation;

import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs before the database initializer releases dependent beans. The old
 * application must be stopped: source history is immutable during the upgrade.
 * No live aggregation cursor or historical retention cut is changed here.
 */
public final class LegacyAggregateMigration {
    private static final Logger log = LoggerFactory.getLogger(LegacyAggregateMigration.class);
    private static final int DEFAULT_BATCH = 50_000;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final int batchSize;

    public LegacyAggregateMigration(DataSource dataSource) {
        this(dataSource, DEFAULT_BATCH);
    }

    public LegacyAggregateMigration(DataSource dataSource, int batchSize) {
        if (batchSize <= 0) throw new IllegalArgumentException("Invalid migration batch size");
        jdbc = new JdbcTemplate(dataSource);
        transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
        this.batchSize = batchSize;
    }

    public void migrate() {
        if (exists(Source.MINUTE) || exists(Source.ROLLUP)) {
            log.info("event=LEGACY_AGGREGATE_MIGRATION_STARTED batch_size={}", batchSize);
        }
        while (migrateBatch()) {
            // Each successful iteration has already committed its checkpoint.
        }
    }

    /** Returns true if the next transaction should continue the migration. */
    public boolean migrateBatch() {
        long started = System.nanoTime();
        Batch result = transaction.execute(status -> advance());
        if (result == null) throw new IllegalStateException("Migration transaction returned no result");
        if (result.source() != null) {
            log.info("event=LEGACY_AGGREGATE_MIGRATION source={} batch_rows={} inserted={} processed_total={} inserted_total={} completed={} duration_ms={}",
                    result.source(), result.rows(), result.inserted(), result.processedTotal(),
                    result.insertedTotal(), result.completed(), (System.nanoTime() - started) / 1_000_000);
        }
        return result.more();
    }

    private Batch advance() {
        var checkpoint = jdbc.queryForObject("""
            SELECT stage,cursor_host,cursor_target,cursor_resolution,cursor_at,processed_rows,inserted_rows
            FROM ping_aggregate_migration WHERE id=1 FOR UPDATE
            """, (rs, row) -> new Checkpoint(rs.getInt(1),
                rs.getString(2) == null ? null : new Key(rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong(5)),
                rs.getLong(6), rs.getLong(7)));
        if (checkpoint == null) throw new IllegalStateException("Missing migration checkpoint");

        if (checkpoint.stage() == 0 && checkpoint.cursor() == null
                && !exists(Source.MINUTE) && !exists(Source.ROLLUP)) {
            return new Batch(null, 0, 0, 0, 0, true, false);
        }
        if (checkpoint.stage() == 2) {
            // Both key ranges have been processed. PostgreSQL commits the drops
            // and reset together; any failure leaves the old tables protected.
            jdbc.execute("DROP TABLE IF EXISTS ping_minute");
            jdbc.execute("DROP TABLE IF EXISTS ping_rollup");
            reset(0);
            return new Batch("finalized", 0, 0, 0, 0, true, false);
        }

        Source source = Source.values()[checkpoint.stage()];
        if (!exists(source)) {
            if (checkpoint.cursor() != null) {
                throw new IllegalStateException("Legacy migration source disappeared: " + source.table);
            }
            reset(checkpoint.stage() + 1);
            return new Batch(source.table, 0, 0, 0, 0, true, true);
        }
        if (source == Source.MINUTE && checkpoint.cursor() == null) {
            jdbc.execute("ALTER TABLE ping_minute ADD COLUMN IF NOT EXISTS latency_min DOUBLE PRECISION");
            jdbc.execute("ALTER TABLE ping_minute ADD COLUMN IF NOT EXISTS latency_max DOUBLE PRECISION");
        }

        List<Object> parameters = new ArrayList<>();
        String lower = "";
        if (checkpoint.cursor() != null) {
            lower = " WHERE (" + source.keys + ") > (" + source.placeholders + ")";
            source.addKey(parameters, checkpoint.cursor());
        }
        var keys = new ArrayList<>(parameters);
        keys.add(batchSize);
        var boundary = jdbc.query("SELECT " + source.keySelection + " FROM " + source.table
                        + lower + " ORDER BY " + source.keys + " LIMIT ?",
                (rs, row) -> new Key(rs.getString(1), rs.getString(2), rs.getLong(3), rs.getLong(4)),
                keys.toArray());
        if (boundary.isEmpty()) {
            reset(checkpoint.stage() + 1);
            return new Batch(source.table, 0, 0, checkpoint.processed(), checkpoint.inserted(), true, true);
        }

        Key last = boundary.getLast();
        String upper = (lower.isEmpty() ? " WHERE " : " AND ") + "(" + source.keys + ") <= (" + source.placeholders + ")";
        source.addKey(parameters, last);
        int inserted = jdbc.update("""
            INSERT INTO ping_aggregate(host_id,target,resolution,bucket_at,total_pings,healthy,degraded,lost,
                errors,latency_sum,last_sample_at,valid_minutes,latency_min,latency_max)
            SELECT %s FROM %s%s%s ORDER BY %s ON CONFLICT DO NOTHING
            """.formatted(source.selection, source.table, lower, upper, source.keys), parameters.toArray());
        long processedTotal = checkpoint.processed() + boundary.size();
        long insertedTotal = checkpoint.inserted() + inserted;
        jdbc.update("""
            UPDATE ping_aggregate_migration SET cursor_host=?,cursor_target=?,cursor_resolution=?,cursor_at=?,
                processed_rows=?,inserted_rows=? WHERE id=1
            """, last.host(), last.target(), last.resolution(), last.at(), processedTotal, insertedTotal);
        return new Batch(source.table, boundary.size(), inserted, processedTotal, insertedTotal, false, true);
    }

    private boolean exists(Source source) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM information_schema.tables
                WHERE table_schema=current_schema AND LOWER(table_name)=?)
            """, Boolean.class, source.table));
    }

    private void reset(int stage) {
        jdbc.update("""
            UPDATE ping_aggregate_migration SET stage=?,cursor_host=NULL,cursor_target=NULL,
                cursor_resolution=NULL,cursor_at=NULL,processed_rows=0,inserted_rows=0 WHERE id=1
            """, stage);
    }

    private enum Source {
        MINUTE("ping_minute", "host_id,target,minute_at", "?,?,?",
                "host_id,target,CAST(60000 AS BIGINT),minute_at",
                """
                host_id,target,60000,minute_at,total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,
                CASE WHEN healthy+degraded+lost>0 THEN 1 ELSE 0 END,latency_min,latency_max
                """),
        ROLLUP("ping_rollup", "host_id,target,resolution,bucket_at", "?,?,?,?",
                "host_id,target,resolution,bucket_at",
                """
                host_id,target,resolution,bucket_at,total_pings,healthy,degraded,lost,errors,latency_sum,last_sample_at,
                valid_minutes,NULL,NULL
                """);

        private final String table;
        private final String keys;
        private final String placeholders;
        private final String keySelection;
        private final String selection;

        Source(String table, String keys, String placeholders, String keySelection, String selection) {
            this.table = table;
            this.keys = keys;
            this.placeholders = placeholders;
            this.keySelection = keySelection;
            this.selection = selection;
        }

        void addKey(List<Object> parameters, Key key) {
            parameters.add(key.host());
            parameters.add(key.target());
            if (this == ROLLUP) parameters.add(key.resolution());
            parameters.add(key.at());
        }
    }

    private record Key(String host, String target, long resolution, long at) {}
    private record Checkpoint(int stage, Key cursor, long processed, long inserted) {}
    private record Batch(String source, int rows, int inserted, long processedTotal, long insertedTotal,
                         boolean completed, boolean more) {}
}
