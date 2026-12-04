package br.com.scriptping.fiber;

import br.com.scriptping.fiber.FiberInventory.Olt;
import br.com.scriptping.fiber.FiberInventory.Onu;
import br.com.scriptping.hosts.ManagedHost;
import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class FiberController {
    private static final Logger LOG = LoggerFactory.getLogger(FiberController.class);
    private static final Pattern ACCENTS = Pattern.compile("\\p{M}+");
    private final FiberInventory inventory;

    private final OltMonitoring monitoring;

    public FiberController(FiberInventory inventory, OltMonitoring monitoring) {
        this.inventory = inventory;
        this.monitoring = monitoring;
    }

    @GetMapping("/olt")
    String list(@RequestParam(defaultValue = "") List<String> groupId,
                @RequestParam(defaultValue = "") List<String> hostId,
                @RequestParam(defaultValue = "all") String onuStatus,
                Model model, org.springframework.security.core.Authentication authentication) {
        var olts = inventory.olts();
        var selectedGroups = Set.copyOf(groupId);
        var selectedHosts = Set.copyOf(hostId);
        var groups = new LinkedHashMap<String, ManagedHost.Choice>();
        olts.forEach(olt -> olt.groups().forEach(group -> groups.putIfAbsent(group.id(), group)));
        var filtered = olts.stream()
            .filter(olt -> selectedGroups.isEmpty() || olt.groups().stream().anyMatch(group -> selectedGroups.contains(group.id())))
            .filter(olt -> selectedHosts.isEmpty() || selectedHosts.contains(olt.id()))
            .filter(olt -> switch (onuStatus) {
                case "online" -> olt.online() > 0;
                case "offline" -> olt.offline() > 0;
                default -> true;
            }).toList();
        model.addAttribute("olts", filtered);
        model.addAttribute("oltOptions", olts);
        model.addAttribute("groups", groups.values().stream()
            .sorted(Comparator.comparing(ManagedHost.Choice::name, String.CASE_INSENSITIVE_ORDER)).toList());
        model.addAttribute("selectedGroups", selectedGroups);
        model.addAttribute("selectedHosts", selectedHosts);
        model.addAttribute("onuStatus", Set.of("online", "offline").contains(onuStatus) ? onuStatus : "all");
        if (authentication.getAuthorities().stream().anyMatch(role -> role.getAuthority().equals("ROLE_ADMIN"))) {
            model.addAttribute("candidates", inventory.candidates(olts));
        }
        return "fiber-olts";
    }

    @PostMapping("/olt")
    String register(@RequestParam(defaultValue = "") List<String> hostId, RedirectAttributes redirect) {
        try {
            int added = inventory.register(hostId);
            redirect.addFlashAttribute("notice", "OLTs importadas: " + added + ".");
        } catch (ResponseStatusException ex) {
            redirect.addFlashAttribute("error", ex.getReason());
        }
        return "redirect:/olt";
    }

    @GetMapping("/olt/{id}")
    String details(@PathVariable String id, Model model) {
        model.addAttribute("olt", inventory.olt(id));
        model.addAttribute("onuData", inventory.oltOnus(id));
        return "fiber-olt";
    }

    @GetMapping("/olt/{id}/monitoramento")
    @ResponseBody
    OltMonitoring.Dashboard monitoring(@PathVariable String id, @RequestParam(required = false) String interfaceId) {
        inventory.olt(id);
        try {
            return monitoring.read(id, interfaceId);
        } catch (RuntimeException ex) {
            LOG.warn("Falha ao consultar o Zabbix para a OLT {}", id, ex);
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY,
                "Não foi possível consultar o Zabbix.");
        }
    }

    @PostMapping("/olt/{id}/escanear")
    String scan(@PathVariable String id, RedirectAttributes redirect) {
        try {
            var result = inventory.scan(id);
            redirect.addFlashAttribute("notice", "%d ONUs encontradas, %d incluídas e %d atualizadas."
                .formatted(result.found(), result.added(), result.updated()));
        } catch (ResponseStatusException ex) {
            if (ex.getCause() != null) LOG.warn("Falha no escaneamento da OLT {}", id, ex);
            redirect.addFlashAttribute("error", ex.getReason());
        } catch (RuntimeException ex) {
            LOG.error("Erro inesperado no escaneamento da OLT {}", id, ex);
            redirect.addFlashAttribute("error",
                "Ocorreu um erro inesperado no escaneamento. Consulte o console do Routiva para ver a causa.");
        }
        redirect.addAttribute("id", id);
        return "redirect:/olt/{id}";
    }

    @GetMapping("/clientes/fibra")
    String clients(@RequestParam(defaultValue = "") List<String> oltId,
                   @RequestParam(defaultValue = "") String pon,
                   @RequestParam(defaultValue = "") String search, Model model) {
        var olts = inventory.olts();
        Map<String, Olt> byId = olts.stream().collect(Collectors.toMap(Olt::id, olt -> olt));
        var selected = Set.copyOf(oltId);
        String query = normalize(search.strip());
        var all = inventory.clients().stream()
            .filter(onu -> byId.containsKey(onu.hostId()))
            .filter(onu -> selected.isEmpty() || selected.contains(onu.hostId())).toList();
        var interfaces = all.stream().map(Onu::pon).filter(Objects::nonNull).distinct().sorted().toList();
        var filtered = all.stream().filter(onu -> pon.isEmpty() || pon.equals(onu.pon()))
            .filter(onu -> normalize(onu.mac()).contains(query) || normalize(onu.serialNumber()).contains(query)
                || normalize(onu.description()).contains(query))
            .sorted(Comparator.comparing((Onu onu) -> byId.get(onu.hostId()).name(), String.CASE_INSENSITIVE_ORDER))
            .toList();
        model.addAttribute("olts", olts);
        model.addAttribute("oltNames", byId);
        model.addAttribute("selected", selected);
        model.addAttribute("interfaces", interfaces);
        model.addAttribute("pon", pon);
        model.addAttribute("search", search);
        model.addAttribute("clients", filtered);
        return "fiber-clients";
    }

    private static String normalize(String value) {
        return value == null ? "" : ACCENTS.matcher(Normalizer.normalize(value, Normalizer.Form.NFD))
            .replaceAll("").toLowerCase(Locale.ROOT);
    }
}
