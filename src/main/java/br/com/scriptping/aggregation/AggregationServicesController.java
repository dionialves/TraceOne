package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;
import br.com.scriptping.web.BreadcrumbItem;
import java.security.Principal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
@RequestMapping("/configuracao/servicos")
public class AggregationServicesController {
    private final AvailabilitySettings settings;
    private final AggregationExecutionStore executions;

    private final AggregationServiceSchedule schedule;

    public AggregationServicesController(AvailabilitySettings settings, AggregationExecutionStore executions,
                                         AggregationServiceSchedule schedule) {
        this.schedule=schedule;
        this.settings = settings;
        this.executions = executions;
    }

    @GetMapping
    String page() { return "services"; }

    @GetMapping("/agregacao")
    String aggregationPage(Model model) {
        model.addAttribute("breadcrumbs", List.of(new BreadcrumbItem("Configuração"),
            new BreadcrumbItem("Serviços", "/configuracao/servicos"),
            new BreadcrumbItem("Agregação de dados")));
        model.addAttribute("cycleFields",AvailabilitySettings.sections().get("Agregação"));
        model.addAttribute("destinations",AggregationResolution.MINUTES);
        return "aggregation-service";
    }

    public record Configuration(long revision, boolean enabled, int intervalMs, int batchSize, int initialDelayMs, Map<String,Double> cycles) {}
    public record Update(long revision, Boolean enabled, Integer intervalMs, Integer batchSize, Integer initialDelayMs, Map<String,Double> cycles) {}
    public record Schedule(int minutes, boolean enabled, int intervalMs, Long nextAt, AggregationExecutionStore.Execution latest) {}
    public record View(Configuration configuration, AggregationExecutionStore.Execution latest,
                       List<AggregationExecutionStore.Execution> history, int page, int total, int size,
                       AggregationExecutionStore.Execution stageExecution, List<AggregationExecutionStore.Stage> stages,
                       AggregationExecutionStore.Stage currentStage,List<Schedule> schedule) {}

    private Configuration configuration() {
        var state = settings.state();
        var values = state.config();
        var cycles=new HashMap<String,Double>();
        values.values().forEach((k,v)->{ if (k.startsWith("cycle")) cycles.put(k,v); });
        return new Configuration(state.revision(), values.flag("aggregationEnabled"), values.number("aggregation"),
            values.number("batch"), values.number("aggregationDelay"),cycles);
    }

    @ResponseBody
    @GetMapping("/agregacao/api")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View status(@RequestParam(defaultValue="1") int page,
                       @RequestParam(required=false) Long executionId) {
        int size = 10, total = executions.count();
        int currentPage = Math.max(1, Math.min(page, Math.max(1, (total+size-1)/size)));
        var latest = executions.latest();
        var stageExecution = executionId == null ? latest : executions.find(executionId);
        var stages = stageExecution == null ? List.<AggregationExecutionStore.Stage>of() : executions.stages(stageExecution.id());
        var latestStages = latest == null ? List.<AggregationExecutionStore.Stage>of()
            : stageExecution != null && stageExecution.id() == latest.id() ? stages : executions.stages(latest.id());
        var currentStage = latestStages.stream().filter(stage -> "RUNNING".equals(stage.status()))
            .findFirst().orElse(null);
        var plans=AggregationResolution.MINUTES.stream().map(minutes->{
            var cycle=AggregationCycle.of(settings.current(),minutes);
            return new Schedule(minutes,cycle.active(),cycle.intervalMs(),schedule.nextAt(minutes),executions.latestFor(minutes));
        }).toList();
        return new View(configuration(), latest, executions.recent(currentPage, size), currentPage, total, size,
            stageExecution, stages, currentStage,plans);
    }

    @ResponseBody
    @PostMapping("/agregacao/api")
    public Configuration save(@RequestBody Update update, Principal principal) {
        if (update.enabled() == null || update.intervalMs() == null || update.batchSize() == null || update.initialDelayMs() == null)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Preencha todos os campos.");
        var state = settings.state();
        if (state.revision() != update.revision())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Configuração alterada. Atualize a página.");
        var values = new HashMap<>(state.config().values());
        if (update.cycles()!=null) {
            for (var entry:update.cycles().entrySet()) {
                if (!entry.getKey().startsWith("cycle") || !values.containsKey(entry.getKey()) || entry.getValue()==null)
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"Parâmetro de ciclo inválido.");
                values.put(entry.getKey(),entry.getValue());
            }
        }
        values.put("aggregationEnabled", update.enabled() ? 1d : 0d);
        values.put("aggregation", update.intervalMs().doubleValue());
        values.put("batch", update.batchSize().doubleValue());
        values.put("aggregationDelay", update.initialDelayMs().doubleValue());
        try {
            settings.save(update.revision(), values, principal.getName());
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
        }
        return configuration();
    }
}
