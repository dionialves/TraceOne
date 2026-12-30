package br.com.scriptping.availability;

import br.com.scriptping.aggregation.MinuteAggregationService;
import br.com.scriptping.web.BreadcrumbItem;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/configuracao/servicos/indicadores")
public class IndicatorServiceController {
    private final JdbcTemplate db;
    private final IndicatorProjection projection;
    private final IndicatorWorker worker;
    private final MinuteAggregationService history;

    IndicatorServiceController(JdbcTemplate db,IndicatorProjection projection,IndicatorWorker worker,
                               MinuteAggregationService history) {
        this.db=db;
        this.projection=projection;
        this.worker=worker;
        this.history=history;
    }

    @GetMapping
    String page(Model model) {
        model.addAttribute("breadcrumbs",List.of(new BreadcrumbItem("Configuração"),
            new BreadcrumbItem("Serviços","/configuracao/servicos"),new BreadcrumbItem("Indicadores de disponibilidade")));
        return "indicator-service";
    }

    record Window(String label,boolean ready,double progress) {}
    record Execution(long finished,String stage,long duration,long rows,int hosts,int indicators) {}
    record Status(IndicatorProjection.State config,String status,long complete,List<Window> windows,List<Execution> executions) {}
    record Update(Long revision,Boolean enabled,int batchSize,int pauseMs,int timeoutSeconds) {}

    @ResponseBody
    @GetMapping("/api")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    Status status() {
        var state=projection.state(false);
        var starts=new HashMap<Integer,Long>();
        db.query("SELECT period_minutes,start_at FROM indicator_window",rs->{
            starts.put(rs.getInt(1),rs.getLong(2));
        });
        var windows=IndicatorProjection.PERIODS.stream().map(p->{
            long start=starts.getOrDefault(p.minutes(),p.from(state.through()));
            boolean ready=state.through()>0 && state.loadedFrom()<=start;
            double progress=ready?100:100d*(state.through()-state.loadedFrom())/Math.max(1,state.through()-start);
            return new Window(p.label(),ready,progress);
        }).toList();
        var executions=db.query("""
            SELECT finished_at,stage,duration_ms,source_rows,hosts,indicators
            FROM indicator_execution ORDER BY batch_id DESC LIMIT 100
            """,(rs,n)->new Execution(rs.getLong(1),rs.getString(2),rs.getLong(3),rs.getLong(4),rs.getInt(5),rs.getInt(6)));
        return new Status(state,state.enabled()?worker.status():"Desativado",history.progress().completeThrough(),windows,executions);
    }

    @ResponseBody
    @PostMapping("/api")
    void save(@RequestBody Update update) {
        if (update.revision()==null || update.enabled()==null || update.batchSize()<1 || update.batchSize()>50000
            || update.pauseMs()<0 || update.pauseMs()>10000 || update.timeoutSeconds()<1 || update.timeoutSeconds()>25)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Configuração inválida");
        if (db.update("""
            UPDATE indicator_service SET enabled=?,batch_size=?,pause_ms=?,timeout_seconds=?,revision=revision+1
            WHERE id=1 AND revision=?
            """,update.enabled(),update.batchSize(),update.pauseMs(),update.timeoutSeconds(),update.revision())==0)
            throw new ResponseStatusException(HttpStatus.CONFLICT,"Atualize a configuração");
    }
}
