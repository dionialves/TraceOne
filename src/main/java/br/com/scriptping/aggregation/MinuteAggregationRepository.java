package br.com.scriptping.aggregation;

import java.util.List;

import br.com.scriptping.ingestion.PingSample;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface MinuteAggregationRepository extends JpaRepository<PingAggregate, AggregateKey> {

    @Query(value = "select id from ping_ingestion_guard where id = 1 for update", nativeQuery = true)
    int lockIngestion();

    @Query("select coalesce(max(s.id), 0L) from PingSampleRow s")
    long latestSampleId();

    @Query("select p from AggregationProgress p where p.id = 1")
    AggregationProgress progress();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from AggregationProgress p where p.id = 1")
    AggregationProgress lockProgress();

    @Query("""
        select new br.com.scriptping.ingestion.PingSample(
            s.id, s.hostId, s.target, s.measuredAt, s.latency, s.error, s.latencyLimit)
        from PingSampleRow s where s.id > :after and s.id <= :through order by s.id
        """)
    List<PingSample> samples(@Param("after") long after, @Param("through") long through, Pageable page);

    @Query("select m from PingAggregate m where m.key in :keys")
    List<PingAggregate> minutes(@Param("keys") List<AggregateKey> keys);

}
