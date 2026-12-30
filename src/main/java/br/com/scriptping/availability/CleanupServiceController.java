package br.com.scriptping.availability;

import br.com.scriptping.cleanup.CleanupExecutionStore;
import br.com.scriptping.web.BreadcrumbItem;
import java.security.Principal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/configuracao/servicos/limpeza")
public class CleanupServiceController {
    private static final String PAGE = "redirect:/configuracao/servicos/limpeza";
    private final AvailabilitySettings settings;
    private final AvailabilitySchedules schedules;
    private final CleanupExecutionStore executions;

    public CleanupServiceController(AvailabilitySettings settings, AvailabilitySchedules schedules, CleanupExecutionStore executions) {
        this.settings=settings;
        this.schedules=schedules;
        this.executions=executions;
    }

    private List<AvailabilitySettings.Field> fields() {
        return AvailabilitySettings.sections().get("Retenção de dados").stream()
            .filter(f -> f.key().startsWith("cleanup")).toList();
    }

    @GetMapping
    String page(Model model) {
        var state=settings.state();
        model.addAttribute("breadcrumbs",List.of(new BreadcrumbItem("Configuração"),
            new BreadcrumbItem("Serviços","/configuracao/servicos"),new BreadcrumbItem("Limpeza de dados")));
        model.addAttribute("fields",fields());
        model.addAttribute("values",state.config().values());
        model.addAttribute("revision",state.revision());
        return "cleanup-service";
    }

    @PostMapping
    String save(@RequestParam long revision, @RequestParam Map<String,String> form, Principal principal, RedirectAttributes redirect) {
        try {
            var values=new HashMap<>(settings.current().values());
            values.put("cleanup",form.containsKey("cleanup") ? 1d : 0d);
            for (var f:fields()) {
                if (f.key().equals("cleanup")) continue;
                String value=form.get(f.key());
                if (value==null || value.isBlank()) throw new IllegalArgumentException("Preencha todos os campos.");
                values.put(f.key(),Double.valueOf(value));
            }
            settings.save(revision,values,principal.getName());
            redirect.addFlashAttribute("feedback","Configuração salva.");
        } catch (IllegalArgumentException failure) {
            redirect.addFlashAttribute("error",failure instanceof NumberFormatException ? "Valor numérico inválido." : failure.getMessage());
        }
        return PAGE;
    }

    @PostMapping("/executar")
    String run(RedirectAttributes redirect) {
        if (!settings.current().flag("cleanup")) redirect.addFlashAttribute("error","Ative e salve o serviço antes de executar.");
        else if (schedules.requestCleanup()) redirect.addFlashAttribute("feedback","Limpeza solicitada em segundo plano.");
        else redirect.addFlashAttribute("feedback","Já existe uma limpeza em andamento.");
        return PAGE;
    }

    public record View(boolean enabled, boolean running, CleanupExecutionStore.Execution latest,
                       List<CleanupExecutionStore.Execution> history, int page, int total, int size) {}

    @ResponseBody
    @GetMapping("/api")
    @org.springframework.transaction.annotation.Transactional(readOnly=true, isolation=org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public View status(@RequestParam(defaultValue="1") int page) {
        int size=10,total=executions.count();
        int selected=Math.max(1,Math.min(page,Math.max(1,(total+size-1)/size)));
        return new View(settings.current().flag("cleanup"),schedules.running(),executions.latest(),
            executions.recent(selected,size),selected,total,size);
    }
}
