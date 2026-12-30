package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Each invocation accounts for one destination and one bounded cycle. */
@Service
public class MinuteAggregationScheduled {
    private static final Logger LOG=LoggerFactory.getLogger("routiva.indicators");
    private final MinuteAggregationService summaries;
    private final int pageSize;
    private final java.util.Map<Integer,Integer> reducedBatches=new java.util.HashMap<>();
    @Autowired private AvailabilitySettings settings;
    @Autowired private AggregationExecutionStore executions;

    public MinuteAggregationScheduled(MinuteAggregationService summaries,
            @Value("#{availabilitySettings.number('batch')}") int pageSize) {
        if (pageSize<1 || pageSize>100000) throw new IllegalArgumentException("Invalid aggregation page size");
        this.summaries=summaries;
        this.pageSize=pageSize;
    }

    private AvailabilitySettings.Values config() {
        return settings==null ? AvailabilitySettings.seed() : settings.current();
    }

    public void aggregate() { run(AggregationCycle.of(config(),1),()->null); }

    private boolean active(int minutes) {
        return !Thread.currentThread().isInterrupted() && AggregationCycle.of(config(),minutes).active();
    }

    private boolean delayed(long now) {
        var progress=summaries.progress();
        return progress.cursor()<progress.boundary() || progress.completeThrough()==0 ||
            now-progress.completeThrough()>config().number("cycleLag")*60_000L;
    }

    private String waitBetween(int ms,AggregationCycle cycle,Supplier<String> guard,long deadline)
            throws InterruptedException {
        long until=Math.min(deadline,System.nanoTime()+ms*1_000_000L);
        while (System.nanoTime()<until) {
            if (!active(cycle.minutes())) return "STOPPED";
            String reason=guard.get();
            if (reason!=null) return reason;
            Thread.sleep(Math.clamp((until-System.nanoTime())/1_000_000L,1,100));
        }
        return null;
    }

    synchronized String run(AggregationCycle cycle,Supplier<String> guard) {
        int m=cycle.minutes();
        if (!active(m)) return "STOPPED";
        long reference=System.currentTimeMillis();
        long deadline=System.nanoTime()+cycle.seconds()*1_000_000_000L;
        int configured=settings==null?pageSize:cycle.batch();
        int batchSize=Math.min(configured,reducedBatches.getOrDefault(m,configured));
        long id=executions==null?0:executions.begin(reference,cycle,batchSize);
        int batches=0, rows=0, retries=0;
        String status="LIMIT", error=null;
        MinuteAggregationService.RawTarget target=null;
        try {
            while (rows<cycle.maxRows() && batches<cycle.maxBatches() && System.nanoTime()<deadline) {
                if (!active(m)) { status="STOPPED"; break; }
                String reason=guard.get();
                if (reason!=null) { status=reason; break; }
                int limit=Math.min(batchSize,cycle.maxRows()-rows);
                boolean done;
                try {
                    if (m==1) {
                        if (target==null) {
                            target=summaries.capture(cycle,reference);
                            if (executions!=null) executions.capture(id,target);
                        }
                        var batch=summaries.rawBatch(cycle,target,limit);
                        rows+=Math.toIntExact(batch.rows());
                        if (executions!=null) executions.raw(id,batch);
                        LOG.info("event=MINUTE_BATCH_COMMITTED cursor={} boundary={} pings={} summaries={}",
                            batch.cursor(),batch.boundary(),batch.rows(),batch.summaries());
                        done=batch.cursor()>=target.boundary();
                        // A resumed cut publishes its original time before capturing today's pending IDs.
                        if (done && target.reference()<reference) { target=null; done=false; }
                    } else {
                        if (delayed(System.currentTimeMillis())) { status="BACKLOG"; break; }
                        var result=summaries.promoteBatch(config(),reference,cycle,limit);
                        if (!result.advanced() && result.pending()>0) { status="BACKLOG"; break; }
                        rows+=Math.toIntExact(result.sourceRows());
                        if (executions!=null && result.advanced()) executions.history(id,cycle.source(),result);
                        done=result.pending()==0;
                    }
                } catch (RuntimeException failure) {
                    if (!BatchTimeout.matches(failure) || retries>=3) throw failure;
                    batchSize=BatchTimeout.reduce(limit);
                    reducedBatches.put(m,batchSize);
                    if (executions!=null) executions.retry(id,batchSize,"Tempo limite excedido");
                    String stop=waitBetween(10000 << retries++,cycle,guard,deadline);
                    if (stop!=null) { status=stop; break; }
                    if (System.nanoTime()>=deadline) { status="RETRY"; error="Tempo limite excedido"; break; }
                    continue;
                }
                batches++;
                if (!active(m)) { status="STOPPED"; break; }
                if (done) { status="COMPLETED"; break; }
                if (rows>=cycle.maxRows() || batches>=cycle.maxBatches()) break;
                String stop=waitBetween(cycle.pauseMs(),cycle,guard,deadline);
                if (stop!=null) { status=stop; break; }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            status="STOPPED";
        } catch (RuntimeException failure) {
            status="FAILED";
            error=BatchTimeout.matches(failure)?"Tempo limite excedido":failure.getClass().getSimpleName();
            LOG.error("event=MINUTE_AGGREGATION_FAILED destination={} next_cycle=retry",m,failure);
        } finally {
            if (executions!=null) {
                executions.finishStage(id,cycle.source(),status);
                executions.finish(id,status,error);
            }
        }
        if (retries==0 && rows>0 && ("COMPLETED".equals(status) || "LIMIT".equals(status))) {
            int recovered=batchSize+Math.max(1,batchSize/4);
            if (recovered>=configured) reducedBatches.remove(m);
            else reducedBatches.put(m,recovered);
        }
        LOG.info("event=MINUTE_AGGREGATION_{} destination={} rows={} batches={} retries={} total_ms={}",
            status,m,rows,batches,retries,System.currentTimeMillis()-reference);
        return status;
    }
}
