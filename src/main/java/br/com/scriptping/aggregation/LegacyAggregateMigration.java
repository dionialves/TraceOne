package br.com.scriptping.aggregation;

import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** Metadata-only startup transition. The regular retention service drains legacy minutes. */
public final class LegacyAggregateMigration {
    private static final Logger LOG = LoggerFactory.getLogger("routiva.indicators");
    private final JdbcTemplate jdbc;

    public LegacyAggregateMigration(DataSource dataSource) {
        this(new JdbcTemplate(dataSource));
    }

    LegacyAggregateMigration(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void migrate() {
        boolean minutes = exists("ping_minute");
        boolean rollups = exists("ping_rollup");
        if (minutes) {
            jdbc.execute("ALTER TABLE ping_minute ADD COLUMN IF NOT EXISTS latency_min DOUBLE PRECISION");
            jdbc.execute("ALTER TABLE ping_minute ADD COLUMN IF NOT EXISTS latency_max DOUBLE PRECISION");
        }
        publishView(minutes, rollups);
        if (minutes || rollups)
            LOG.info("event=LEGACY_AGGREGATE_TRANSITION_READY minutes={} rollups={}", minutes, rollups);
    }

    boolean exists(String table) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM information_schema.tables
                WHERE table_schema=current_schema AND LOWER(table_name)=?)
            """, Boolean.class, table));
    }

    private void publishView(boolean minutes, boolean rollups) {
        // A previously interrupted copy may have populated the destination. It owns
        // overlapping keys; the old copy must never contribute a second time.
        jdbc.execute("""
            CREATE OR REPLACE VIEW ping_aggregate_history AS
            SELECT host_id,target,resolution,bucket_at,total_pings,healthy,degraded,lost,errors,
                latency_sum,last_sample_at,valid_minutes,latency_min,latency_max FROM ping_aggregate
            """ + (minutes ? """
            UNION ALL
            SELECT m.host_id,m.target,CAST(60000 AS BIGINT),m.minute_at,m.total_pings,m.healthy,
                m.degraded,m.lost,m.errors,m.latency_sum,m.last_sample_at,
                CAST(CASE WHEN m.healthy+m.degraded+m.lost>0 THEN 1 ELSE 0 END AS BIGINT),
                m.latency_min,m.latency_max FROM ping_minute m
            WHERE NOT EXISTS (SELECT 1 FROM ping_aggregate a WHERE a.host_id=m.host_id
                AND a.target=m.target AND a.resolution=60000 AND a.bucket_at=m.minute_at)
            """ : "") + (rollups ? """
            UNION ALL
            SELECT r.host_id,r.target,r.resolution,r.bucket_at,r.total_pings,r.healthy,r.degraded,
                r.lost,r.errors,r.latency_sum,r.last_sample_at,r.valid_minutes,
                CAST(NULL AS DOUBLE PRECISION),CAST(NULL AS DOUBLE PRECISION) FROM ping_rollup r
            WHERE NOT EXISTS (SELECT 1 FROM ping_aggregate a WHERE a.host_id=r.host_id
                AND a.target=r.target AND a.resolution=r.resolution AND a.bucket_at=r.bucket_at)
            """ : ""));
    }

    /** Called only under the aggregation progress lock after historical safety checks. */
    void discardRedundantRollups() {
        if (!exists("ping_rollup")) return;
        boundRetirementLocks();
        publishView(exists("ping_minute"), false);
        jdbc.execute("DROP TABLE ping_rollup");
        LOG.info("event=LEGACY_AGGREGATE_ROLLUPS_DISCARDED");
    }

    /** Called by cleanup after deleting marked rows; never drop a nonempty source. */
    void finishEmptySources() {
        boolean minutes = exists("ping_minute"), rollups = exists("ping_rollup");
        boolean dropMinutes = minutes && empty("ping_minute");
        boolean dropRollups = rollups && empty("ping_rollup");
        if (!dropMinutes && !dropRollups) return;
        boundRetirementLocks();
        publishView(minutes && !dropMinutes, rollups && !dropRollups);
        if (dropMinutes) jdbc.execute("DROP TABLE ping_minute");
        if (dropRollups) jdbc.execute("DROP TABLE ping_rollup");
        LOG.info("event=LEGACY_AGGREGATE_TRANSITION_CLEANUP minutes_removed={} rollups_removed={}", dropMinutes, dropRollups);
    }

    // Retirement is a background transaction. Do not hold the progress lock
    // indefinitely if a dashboard query is still reading the legacy relation.
    private void boundRetirementLocks() {
        jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            if ("PostgreSQL".equals(connection.getMetaData().getDatabaseProductName())) {
                try (var statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout = '2s'");
                }
            }
            return null;
        });
    }

    private boolean empty(String table) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT NOT EXISTS(SELECT 1 FROM " + table + ")", Boolean.class));
    }
}
