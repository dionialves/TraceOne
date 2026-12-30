package br.com.scriptping.availability;

import com.zaxxer.hikari.HikariDataSource;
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

    IndicatorWorker(IndicatorProjection projection,DataSource source) {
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

    @Scheduled(scheduler="projectionScheduler",initialDelayString="${indicators.availability.initial-delay-ms:10000}",
        fixedDelayString="${indicators.availability.poll-ms:5000}")
    void run() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                if (source instanceof HikariDataSource pool && pool.getHikariPoolMXBean()!=null
                    && (pool.getHikariPoolMXBean().getThreadsAwaitingConnection()>0
                    || pool.getHikariPoolMXBean().getActiveConnections()>=Math.max(1,pool.getMaximumPoolSize()-1))) {
                    status="Pausado por uso do pool";
                    return;
                }
                status="Processando";
                int pause=projection.step();
                if (pause<0) {
                    status="Aguardando novos dados";
                    return;
                }
                Thread.sleep(pause);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            status="Falha no lote. Nova tentativa automática";
            LOG.error("event=INDICATOR_BATCH_FAILED",failure);
        }
    }
}
