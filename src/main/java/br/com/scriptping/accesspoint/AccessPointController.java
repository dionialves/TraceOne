package br.com.scriptping.accesspoint;

import br.com.scriptping.fiber.OltMonitoring;
import java.util.*;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.http.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
public class AccessPointController {
    private final AccessPointService service;
    private final OltMonitoring monitoring;
    public AccessPointController(AccessPointService service, OltMonitoring monitoring) {
        this.service = service;
        this.monitoring = monitoring;
    }
    @GetMapping("/ap")
    public String index(Model model, Authentication authentication) {
        if (authentication.getAuthorities().stream().anyMatch(role -> role.getAuthority().equals("ROLE_ADMIN"))) {
            model.addAttribute("candidates", service.candidates());
        }
        return "access-points";
    }

    @PostMapping("/ap")
    public String importHosts(@RequestParam(defaultValue = "") List<String> hostId, RedirectAttributes redirect) {
        try {
            service.define(hostId);
            redirect.addFlashAttribute("notice", "Access Points importados com sucesso.");
        } catch (ResponseStatusException ex) {
            redirect.addFlashAttribute("error", ex.getReason());
        }
        return "redirect:/ap";
    }
    @GetMapping("/ap/{id}") public String page(@PathVariable String id, Model model) {
        model.addAttribute("host", service.pageHost(id));
        var configuration = service.configuration(id);
        var summary = service.refreshSummary(id);
        model.addAttribute("refreshClientCount", summary == null || summary.connectedClients() == null ? "—" : summary.connectedClients().toString());
        model.addAttribute("refreshLastCollected", summary == null || summary.lastCollectedAt() == null ? "—"
            : java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
                .withZone(java.time.ZoneId.of("America/Sao_Paulo"))
                .format(java.time.Instant.ofEpochMilli(summary.lastCollectedAt())));
        model.addAttribute("manufacturer", configuration == null ? null : configuration.manufacturer()); return "host";
    }
    @GetMapping("/ap/{id}/latency/{assessment}")
    public String latencySummary(@PathVariable String id, @PathVariable String assessment, Model model) {
        model.addAttribute("host", service.pageHost(id));
        model.addAttribute("assessment", assessment);
        return "ap-latency-summary";
    }
    @GetMapping("/api/ap") @ResponseBody
    public ResponseEntity<?> list() { return fresh(service.list()); }
    @GetMapping("/api/ap/candidates") @ResponseBody
    public ResponseEntity<?> candidates() { return fresh(service.candidates()); }
    public record Selection(List<String> hostIds) {}
    @PostMapping("/api/ap") @ResponseBody
    public ResponseEntity<?> define(@RequestBody Selection selection) {
        service.define(selection.hostIds()); return fresh(service.list());
    }
    @GetMapping("/api/ap/{id}/{section:overview|interfaces|traffic|wireless}") @ResponseBody
    public ResponseEntity<?> live(@PathVariable String id, @PathVariable String section,
        @RequestParam(required = false) String selectedInterface) {
        var snapshot = service.read(id, section, selectedInterface);
        return fresh(snapshot);
    }
    @GetMapping("/api/ap/{id}/monitoramento") @ResponseBody
    public ResponseEntity<?> monitoring(@PathVariable String id,
        @RequestParam(required = false) String interfaceId) {
        service.pageHost(id);
        try {
            return fresh(monitoring.readTraffic(id, interfaceId));
        } catch (RuntimeException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Não foi possível consultar o Zabbix.", ex);
        }
    }
    @GetMapping("/api/ap/{id}/panel/latest") @ResponseBody
    public ResponseEntity<?> panelLatest(@PathVariable String id) { return fresh(service.panelReadings(id)); }
    @GetMapping("/api/ap/{id}/panel/wireless") @ResponseBody
    public ResponseEntity<?> panelWireless(@PathVariable String id) { return fresh(service.panelWireless(id)); }
    @GetMapping("/api/ap/{id}/configuration") @ResponseBody
    public ResponseEntity<?> configuration(@PathVariable String id) { return fresh(service.configuration(id)); }
    @GetMapping("/api/ap/{id}/latest") @ResponseBody
    public ResponseEntity<?> latest(@PathVariable String id) { return fresh(service.latestReadings(id)); }
    @GetMapping("/api/ap/{id}/wireless/latest") @ResponseBody
    public ResponseEntity<?> latestWireless(@PathVariable String id) {
        return service.latestWireless(id).map(this::fresh)
            .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }
    @DeleteMapping("/api/ap/{id}") @ResponseBody
    public ResponseEntity<?> delete(@PathVariable String id) { service.delete(id); return fresh(Map.of("deleted", true)); }
    private ResponseEntity<?> fresh(Object body) { return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body); }
    @ExceptionHandler(ResponseStatusException.class) @ResponseBody
    public ResponseEntity<?> error(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).cacheControl(CacheControl.noStore())
            .body(Map.of("message", Objects.requireNonNullElse(e.getReason(), "Consulta indisponível.")));
    }
}
