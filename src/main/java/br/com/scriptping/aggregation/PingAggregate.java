package br.com.scriptping.aggregation;

import br.com.scriptping.aggregation.MinuteAggregationService.Summary;
import jakarta.persistence.Column;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

@Entity
@Table(name = "ping_aggregate")
class PingAggregate implements Persistable<AggregateKey> {

    @EmbeddedId
    private AggregateKey key;
    @Column(name = "total_pings")
    private long total;
    private long healthy;
    private long degraded;
    private long lost;
    private long errors;
    @Column(name = "latency_sum")
    private double latencySum;
    @Column(name = "last_sample_at")
    private long lastSampleAt;
    @Column(name = "valid_minutes")
    private long validMinutes;
    @Column(name = "latency_min")
    private Double latencyMin;
    @Column(name = "latency_max")
    private Double latencyMax;

    @Transient
    private boolean newRecord = true;

    protected PingAggregate() {}

    @Override
    public AggregateKey getId() {
        return key;
    }

    @Override
    public boolean isNew() {
        return newRecord;
    }

    @PostLoad
    @PostPersist
    private void markPersisted() {
        newRecord = false;
    }

    PingAggregate(AggregateKey key, Summary summary, double[] range) {
        this.key = key;
        setSummary(summary,range);
    }

    void setSummary(Summary summary, double[] range) {
        // Earlier successful samples with unknown extrema must stay unknown.
        if (range!=null && (healthy+degraded==0 || latencyMin!=null)) {
            latencyMin=latencyMin==null?range[0]:Math.min(latencyMin,range[0]);
            latencyMax=latencyMax==null?range[1]:Math.max(latencyMax,range[1]);
        }
        total = summary.total();
        healthy = summary.healthy();
        degraded = summary.degraded();
        lost = summary.lost();
        errors = summary.errors();
        latencySum = summary.sum();
        lastSampleAt = summary.last();
        // Only minute ingestion mutates these entities; historical levels are immutable SQL aggregates.
        validMinutes = healthy + degraded + lost > 0 ? 1 : 0;
    }

    Summary snapshot() {
        return new Summary(key.endpoint().host(), key.endpoint().target(), key.bucketAt(), total, healthy, degraded,
            lost, errors, latencySum, lastSampleAt);
    }
}
