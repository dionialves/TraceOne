package br.com.scriptping.ingestion;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface SampleIngestionRepository extends Repository<PingSampleRow, Long>, SampleBatchWriter {

    @Query(value = "SELECT id FROM ping_ingestion_guard WHERE id = 1 FOR UPDATE", nativeQuery = true)
    int lockIngestion();

    @Query(value = """
        SELECT COALESCE(MAX(frontier),0) FROM (
            SELECT retained_from AS frontier FROM ping_history_retention WHERE resolution=60000
            UNION ALL SELECT through_at FROM ping_history_promotion WHERE resolution=60000
        ) marks
        """, nativeQuery = true)
    long retainedMinuteFrom();
}
