package br.com.scriptping.aggregation;

import br.com.scriptping.availability.AvailabilitySettings;
import br.com.scriptping.web.BreadcrumbItem;
import java.security.Principal;
import java.util.HashMap;
import java.util.List;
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

    public AggregationServicesController(AvailabilitySettings settings, AggregationExecutionStore executions) {
        this.settings = settings;
        this.executions = executions;
    }

    @GetMapping
    String page() { return "services"; }

    @GetMapping("/agregacao")
    String aggregationPage(Model model) {
        model.addAttribute("breadcrumbs", List.of(new BreadcrumbItem("Configuração"),
            new BreadcrumbItem("Serviços", "/configuracao/servicos"),
            new BreadcrumbItem("Agregação de registros de Ping")));
        return "aggregation-service";
    }

    public record Configuration(long revision, boolean enabled, int intervalMs, int batchSize, int initialDelayMs) {}
    public record Update(long revision, Boolean enabled, Integer intervalMs, Integer batchSize, Integer initialDelayMs) {}
    public record View(Configuration configuration, AggregationExecutionStore.Execution latest,
                       List<AggregationExecutionStore.Execution> history, int page, int total, int size,
                       AggregationExecutionStore.Execution stageExecution, List<AggregationExecutionStore.Stage> stages,
                       AggregationExecutionStore.Stage currentStage) {}

    private Configuration configuration() {
        var state = settings.state();
        var values = state.config();
        return new Configuration(state.revision(), values.flag("aggregationEnabled"), values.number("aggregation"),
            values.number("batch"), values.number("aggregationDelay"));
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
        return new View(configuration(), latest, executions.recent(currentPage, size), currentPage, total, size,
            stageExecution, stages, currentStage);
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
