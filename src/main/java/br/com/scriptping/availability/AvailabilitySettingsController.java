package br.com.scriptping.availability;

import java.security.Principal;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
@RequestMapping("/configuracao/disponibilidade")
public class AvailabilitySettingsController {
    private final AvailabilitySettings settings;
    private final AvailabilitySchedules schedules;
    public AvailabilitySettingsController(AvailabilitySettings settings, AvailabilitySchedules schedules) {
        this.settings=settings;
        this.schedules=schedules;
    }
    private static String date(long time) {
        return DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(AvailabilityPeriod.ZONE).format(Instant.ofEpochMilli(time));
    }

    @GetMapping
    public String page(Model model, @RequestParam(required=false) Long restore) {
        var state=settings.state();
        var values=new HashMap<>(state.config().values());
        var versions=new LinkedHashMap<Long,String>();
        for (var v:state.history().descendingMap().values()) {
            versions.put(v.revision(),"Versão "+v.revision()+" · "+(v.start()==0 ? "Inicial" : date(v.start()))+" · "+v.author());
            if (Objects.equals(restore,v.revision()))
                AvailabilitySettings.sections().get("Classificação").forEach(f -> values.put(f.key(),v.config().get(f.key())));
        }
        model.addAttribute("versions",versions);
        model.addAttribute("restore",restore);
        model.addAttribute("revision",state.revision());
        model.addAttribute("sections",AvailabilitySettings.sections());
        model.addAttribute("values",values);
        model.addAttribute("savedValues",state.config().values());
        model.addAttribute("cleanupRunning",schedules.running());
        model.addAttribute("periods",AvailabilityPeriod.OPTIONS);
        model.addAttribute("pending",state.latest().start()>System.currentTimeMillis() ? date(state.latest().start()) : null);
        return "availability-settings";
    }

    @PostMapping("/limpeza/executar")
    public String executeCleanup(RedirectAttributes redirect) {
        if (!settings.current().flag("cleanup"))
            redirect.addFlashAttribute("error","Ative e salve a limpeza automática antes de executar.");
        else if (schedules.requestCleanup())
            redirect.addFlashAttribute("feedback","Limpeza solicitada. A execução ocorre em segundo plano.");
        else
            redirect.addFlashAttribute("feedback","Já existe uma limpeza em andamento ou aguardando execução.");
        return "redirect:/configuracao/disponibilidade";
    }

    @PostMapping
    public String save(@RequestParam long revision, @RequestParam Map<String,String> fields,
                       Principal principal, RedirectAttributes redirect, Model model) {
        var input=new HashMap<String,Double>();
        try {
            for (var section:AvailabilitySettings.sections().values()) for (var field:section) {
                if (field.key().startsWith("cycle") || field.key().startsWith("cleanup")) {
                    input.put(field.key(),settings.current().get(field.key()));
                    continue;
                }
                String value=fields.get(field.key());
                if (value==null || value.isBlank()) throw new IllegalArgumentException("Preencha todos os campos.");
                input.put(field.key(),Double.valueOf(value.replace(',','.')));
            }
            settings.save(revision,input,principal.getName());
            redirect.addFlashAttribute("feedback","Configuração salva.");
            return "redirect:/configuracao/disponibilidade";
        } catch (IllegalArgumentException ex) {
            page(model,null);
            model.addAttribute("error",ex instanceof NumberFormatException ? "Valor numérico inválido." : ex.getMessage());
            if (input.size()==settings.current().values().size() && revision==settings.state().revision())
                model.addAttribute("values",input);
            return "availability-settings";
        }
    }
}
