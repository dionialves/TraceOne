package br.com.scriptping.availability;

import com.zaxxer.hikari.HikariDataSource;
import br.com.scriptping.aggregation.BatchTimeout;
import javax.sql.DataSource;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

@Component
class IndicatorWorker {
    private final IndicatorProjection projection;
    private final DataSource source;
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger("routiva.indicators");
    private volatile String status="Aguardando";

    private int batchLimit=Integer.MAX_VALUE, window=10, failures, successes;
    private long retryAt;
    private final AvailabilitySettings settings;

    IndicatorWorker(IndicatorProjection projection,DataSource source,AvailabilitySettings settings) {
        this.settings=settings;
        this.projection=projection;
        this.source=source;
    }

    @Bean
    static ThreadPoolTaskScheduler projectionScheduler() {
        var scheduler=new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("availability-projection-");
        return scheduler;
    }

    String status() { return status; }

    @Scheduled(scheduler="projectionScheduler",initialDelayString="${indicators.availability.initial-delay-ms:30000}",
        fixedDelayString="${indicators.availability.poll-ms:5000}")
    void run() {
        if (System.currentTimeMillis()<retryAt) return;
        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (source instanceof HikariDataSource pool && pool.getHikariPoolMXBean()!=null
                    && (pool.getHikariPoolMXBean().getThreadsAwaitingConnection()>0
                    || pool.getHikariPoolMXBean().getActiveConnections()*100L>=settings.number("cyclePool")*(long)pool.getMaximumPoolSize())) {
                    status="Pausado por uso do pool";
                    return;
                }
                status="Processando";
                int pause=projection.step(batchLimit,window);
                failures=0;
                if (pause>=0 && ++successes>=5) {
                    successes=0;
                    window=Math.min(10,window*2);
                    batchLimit=batchLimit>=50000?Integer.MAX_VALUE:batchLimit*2;
                }
                if (pause<0) {
                    status="Aguardando novos dados";
                    return;
                }
                Thread.sleep(pause);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            successes=0;
            int delay=10 << Math.min(3,failures++);
            retryAt=System.currentTimeMillis()+delay*1000L;
            if (BatchTimeout.matches(failure)) {
                int configured=projection.state(false).batchSize();
                batchLimit=BatchTimeout.reduce(Math.min(batchLimit,configured));
                window=Math.max(1,window/2);
                status="Tempo limite excedido. Nova tentativa em "+delay+" s com lote de "+batchLimit+" e janela de "+window+" min";
            } else {
                status="Falha no lote ("+failure.getClass().getSimpleName()+"). Nova tentativa em "+delay+" s";
            }
            LOG.error("event=INDICATOR_BATCH_FAILED",failure);
        }
    }
}
