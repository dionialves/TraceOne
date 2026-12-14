package br.com.scriptping.fiber;

import br.com.scriptping.fiber.FiberInventory.ConnectionQuality;
import br.com.scriptping.fiber.FiberInventory.Olt;
import br.com.scriptping.fiber.FiberInventory.Onu;
import br.com.scriptping.hosts.ManagedHost;
import br.com.scriptping.ixc.LoginLinkProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.http.ResponseEntity;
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
    private final ObjectMapper json;

    public FiberController(FiberInventory inventory, OltMonitoring monitoring, ObjectMapper json) {
        this.inventory = inventory;
        this.monitoring = monitoring;
        this.json = json;
    }

    @GetMapping("/olt")
    String list(@RequestParam(defaultValue = "") List<String> groupId,
                @RequestParam(defaultValue = "") List<String> hostId,
                Model model, org.springframework.security.core.Authentication authentication) {
        var olts = inventory.olts();
        var selectedGroups = Set.copyOf(groupId);
        var selectedHosts = Set.copyOf(hostId);
        var filtered = olts.stream()
            .filter(olt -> selectedGroups.isEmpty() || olt.groups().stream().anyMatch(group -> selectedGroups.contains(group.id())))
            .filter(olt -> selectedHosts.isEmpty() || selectedHosts.contains(olt.id()))
            .toList();
        model.addAttribute("olts", filtered);
        filterOptions(model, olts, selectedGroups, selectedHosts);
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
        model.addAttribute("deleteBlockedMessage", inventory.hasLinkedOnus(id) ? FiberInventory.DELETE_BLOCKED_MESSAGE : null);
        return "fiber-olt";
    }

    @PostMapping("/olt/{id}/excluir")
    String delete(@PathVariable String id, RedirectAttributes redirect) {
        try {
            inventory.delete(id);
            redirect.addFlashAttribute("notice", "OLT excluída.");
        } catch (ResponseStatusException ex) {
            redirect.addFlashAttribute("error", ex.getReason());
            if (ex.getStatusCode() == org.springframework.http.HttpStatus.CONFLICT) {
                redirect.addAttribute("id", id);
                return "redirect:/olt/{id}";
            }
        }
        return "redirect:/olt";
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

    private record ScanKey(String user, String olt, UUID token) {}
    private final Map<ScanKey, ScanCancellation> scanRequests = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class ScanCancellation {
        private enum State { RUNNING, CANCELLED, COMMITTING }
        private State state = State.RUNNING;

        synchronized boolean cancel() {
            if (state == State.COMMITTING) return false;
            state = State.CANCELLED;
            return true;
        }

        synchronized void check() {
            if (state == State.CANCELLED) throw new java.util.concurrent.CancellationException();
        }

        synchronized void beginCommit() {
            check();
            state = State.COMMITTING;
        }
    }

    @PostMapping("/olt/{id}/escanear/logs/cancel")
    @ResponseBody
    ResponseEntity<Void> cancelScan(@PathVariable String id, @RequestParam UUID token, HttpServletRequest request) {
        var operation = scanRequests.get(new ScanKey(request.getUserPrincipal().getName(), id, token));
        if (operation == null) return ResponseEntity.notFound().build();
        if (!operation.cancel()) return ResponseEntity.status(409).build();
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/olt/{id}/escanear/logs", produces = "application/x-ndjson")
    @ResponseBody
    ResponseEntity<StreamingResponseBody> scanWithLogs(@PathVariable String id, @RequestParam UUID token,
                                                       HttpServletRequest request) {
        WebAsyncUtils.getAsyncManager(request).getAsyncWebRequest().setTimeout(Duration.ofHours(2).toMillis());
        var key = new ScanKey(request.getUserPrincipal().getName(), id, token);
        return LoginLinkProgress.events(json, send -> {
            var operation = new ScanCancellation();
            if (scanRequests.putIfAbsent(key, operation) != null) {
                send.accept(new ScanEvent("error", "A operação já está em andamento."));
                return;
            }
            try {
                send.accept(new ScanEvent("running", "Iniciando coleta na OLT."));
                var result = inventory.scan(id, step -> send.accept(new ScanEvent(step.warning() ? "warning" : "running", step.message())),
                    operation::check, operation::beginCommit);
                send.accept(new ScanEvent("success", "%d ONUs encontradas, %d incluídas e %d atualizadas. Histórico gravado."
                    .formatted(result.found(), result.added(), result.updated())));
            } catch (java.util.concurrent.CancellationException ex) {
                send.accept(new ScanEvent("cancelled", "Atualização cancelada. Os dados anteriores foram preservados."));
            } catch (ResponseStatusException ex) {
                if (ex.getCause() != null) LOG.warn("Falha no escaneamento da OLT {}", id, ex);
                send.accept(new ScanEvent("error", ex.getReason()));
            } catch (java.io.UncheckedIOException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                LOG.error("Erro inesperado no escaneamento da OLT {}", id, ex);
                send.accept(new ScanEvent("error", "Ocorreu um erro inesperado ao atualizar a OLT."));
            } finally {
                scanRequests.remove(key, operation);
            }
        });
    }

    private record ScanEvent(String state, String message, String timestamp) {
        ScanEvent(String state, String message) {
            this(state, message, java.time.Instant.now().toString());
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

    @PostMapping("/clientes/fibra/excluir")
    String deleteOnus(@RequestParam org.springframework.util.MultiValueMap<String, String> form,
                      RedirectAttributes redirect) {
        try {
            int deleted = inventory.deleteOnus(form.getOrDefault("onu", List.of()));
            redirect.addFlashAttribute("notice", "ONUs excluídas: " + deleted + ".");
        } catch (ResponseStatusException ex) {
            redirect.addFlashAttribute("error", ex.getReason());
        }
        var query = new java.util.StringJoiner("&", "?", "").setEmptyValue("");
        for (String filter : List.of("oltId", "groupId", "hostId", "onuStatus", "loginStatus",
                "descriptionStatus", "connection", "mac", "client", "pon", "search")) {
            for (String value : form.getOrDefault(filter, List.of())) {
                query.add(filter + "=" + org.springframework.web.util.UriUtils.encode(value, java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return "redirect:/clientes/fibra" + query;
    }

    @GetMapping("/clientes/fibra")
    String clients(@RequestParam(defaultValue = "") List<String> oltId,
                   @RequestParam(defaultValue = "") List<String> groupId,
                   @RequestParam(defaultValue = "") List<String> hostId,
                   @RequestParam(defaultValue = "all") String onuStatus,
                   @RequestParam(defaultValue = "all") String loginStatus,
                   @RequestParam(defaultValue = "all") String descriptionStatus,
                   @RequestParam(defaultValue = "") List<String> connection,
                   @RequestParam(defaultValue = "") List<String> mac,
                   @RequestParam(defaultValue = "") List<String> client,
                   @RequestParam(defaultValue = "") String pon,
                   @RequestParam(defaultValue = "") String search, Model model) {
        var olts = inventory.olts();
        Map<String, Olt> byId = olts.stream().collect(Collectors.toMap(Olt::id, olt -> olt));
        var selectedGroups = Set.copyOf(groupId);
        var selectedHosts = Set.copyOf(hostId.isEmpty() ? oltId : hostId);
        String query = normalize(search.strip());
        var selectedMacs = mac.stream().map(FiberController::macSearch).filter(value -> !value.isEmpty())
            .collect(Collectors.toSet());
        var clients = inventory.clients().stream().filter(onu -> byId.containsKey(onu.hostId())).toList();
        var macOptions = new TreeMap<String, String>();
        for (var onu : clients) {
            String label = macLabel(onu);
            if (label != null && !macSearch(label).isEmpty()) macOptions.putIfAbsent(macSearch(label), label);
        }
        var connectionOptions = ConnectionQuality.values();
        var selectedConnections = Arrays.stream(connectionOptions)
            .filter(quality -> connection.contains(quality.name())).collect(Collectors.toSet());
        boolean erpConfigured = inventory.erpConfigured();
        String loginFilter = erpConfigured && Set.of("linked", "unlinked").contains(loginStatus) ? loginStatus : "all";
        boolean incorrectDescription = erpConfigured && "incorrect".equals(descriptionStatus);
        var clientOptions = java.util.stream.Stream.concat(
                clients.stream().map(onu -> onu.loginOrMac(erpConfigured)), client.stream())
            .distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
        selectedMacs.forEach(macValue -> macOptions.putIfAbsent(macValue, macValue));
        var selectedClients = Set.copyOf(client);
        var filtered = clients.stream()
            .filter(onu -> selectedClients.isEmpty() || selectedClients.contains(onu.loginOrMac(erpConfigured)))
            .filter(onu -> selectedConnections.isEmpty() || selectedConnections.contains(onu.connectionQuality()))
            .filter(onu -> selectedHosts.isEmpty() || selectedHosts.contains(onu.hostId()))
            .filter(onu -> selectedGroups.isEmpty() || byId.get(onu.hostId()).groups().stream()
                .anyMatch(group -> selectedGroups.contains(group.id())))
            .filter(onu -> switch (onuStatus) {
                case "online" -> onu.present() && "UP".equals(onu.operationalState());
                case "offline" -> onu.present() && "DOWN".equals(onu.operationalState());
                default -> true;
            })
            .filter(onu -> switch (loginFilter) {
                case "linked" -> hasErpLogin(onu);
                case "unlinked" -> !hasErpLogin(onu);
                default -> true;
            })
            .filter(onu -> !incorrectDescription || onu.descriptionDiffers(byId.get(onu.hostId()).manufacturer()))
            .filter(onu -> pon.isEmpty() || pon.equals(onu.pon()))
            .filter(onu -> selectedMacs.isEmpty() || selectedMacs.contains(macSearch(macLabel(onu))))
            .filter(onu -> normalize(onu.mac()).contains(query) || normalize(onu.serialNumber()).contains(query)
                || normalize(onu.description()).contains(query))
            .sorted(Comparator.comparing(onu -> onu.loginOrMac(erpConfigured), String.CASE_INSENSITIVE_ORDER))
            .toList();
        filterOptions(model, olts, selectedGroups, selectedHosts);
        model.addAttribute("onuStatus", Set.of("online", "offline").contains(onuStatus) ? onuStatus : "all");
        model.addAttribute("loginStatus", loginFilter);
        model.addAttribute("incorrectDescription", incorrectDescription);
        model.addAttribute("connectionOptions", connectionOptions);
        model.addAttribute("selectedConnections", selectedConnections);
        model.addAttribute("oltNames", byId);
        model.addAttribute("macOptions", macOptions);
        model.addAttribute("selectedMacs", selectedMacs);
        model.addAttribute("clientOptions", clientOptions);
        model.addAttribute("selectedClients", selectedClients);
        model.addAttribute("clients", filtered);
        model.addAttribute("erpConfigured", erpConfigured);
        model.addAttribute("historyPageSize", FiberInventory.HISTORY_PAGE_SIZE);
        return "fiber-clients";
    }

    @GetMapping("/api/clients/fiber/details")
    @ResponseBody
    FiberInventory.ClientDetails clientDetails(@RequestParam(required = false) Long id,
                                               @RequestParam(required = false) String hostId,
                                               @RequestParam(required = false) String index,
                                               @RequestParam(defaultValue = "1") long page) {
        if (id != null) return inventory.clientDetails(id, page);
        if (hostId == null || index == null) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "Informe a ONU.");
        }
        return inventory.clientDetails(hostId, index, page);
    }

    @GetMapping("/api/clients/fiber/{id}/power")
    @ResponseBody
    ResponseEntity<Map<String, ?>> opticalPower(@PathVariable long id) {
        try {
            return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(Map.of("output", inventory.readOpticalPower(id)));
        } catch (ResponseStatusException ex) {
            if (ex.getCause() != null) LOG.warn("Falha ao consultar potência da ONU {}", id, ex);
            return ResponseEntity.status(ex.getStatusCode()).body(Map.of("message", ex.getReason()));
        }
    }

    @PostMapping(value = "/api/clients/fiber/{id}/login", produces = "application/x-ndjson")
    @ResponseBody
    ResponseEntity<StreamingResponseBody> linkLogin(@PathVariable long id, @RequestParam String login,
                                                     @RequestParam(required = false) UUID token,
                                                     HttpServletRequest request) {
        return LoginLinkProgress.stream(json, Long.toString(id), progress ->
            withCancellation(request, id, token, "Vínculo cancelado.", check ->
                inventory.linkLogin(id, login, message -> { check.run(); progress.accept(message); })));
    }

    private record ProvisioningRequest(String user, long onuId, UUID token) {}
    private final Map<ProvisioningRequest, java.util.concurrent.atomic.AtomicBoolean> provisioningRequests =
        new java.util.concurrent.ConcurrentHashMap<>();

    @PostMapping({"/api/clients/fiber/{id}/provisioning/cancel", "/api/clients/fiber/{id}/login/cancel",
        "/api/clients/fiber/description-batch/cancel"})
    @ResponseBody
    ResponseEntity<Void> cancelProvisioning(@PathVariable(required = false) Long id, @RequestParam UUID token,
                                            HttpServletRequest request) {
        var key = new ProvisioningRequest(request.getUserPrincipal().getName(), id == null ? 0 : id, token);
        var cancelled = provisioningRequests.get(key);
        if (cancelled == null) return ResponseEntity.notFound().build();
        cancelled.set(true);
        return ResponseEntity.noContent().build();
    }

    private void withCancellation(HttpServletRequest request, long id, UUID token, String cancellationMessage,
                                  java.util.function.Consumer<Runnable> operation) {
        var key = new ProvisioningRequest(request.getUserPrincipal().getName(), id, token == null ? UUID.randomUUID() : token);
        var cancelled = new java.util.concurrent.atomic.AtomicBoolean();
        if (provisioningRequests.putIfAbsent(key, cancelled) != null) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT, "A operação já está em andamento.");
        }
        try {
            operation.accept(() -> {
                if (cancelled.get()) throw new OperationCancelled(cancellationMessage);
            });
        } finally {
            provisioningRequests.remove(key, cancelled);
        }
    }

    private static final class OperationCancelled extends ResponseStatusException {
        OperationCancelled(String message) {
            super(org.springframework.http.HttpStatus.CONFLICT, message);
        }
    }

    @PostMapping(value = "/api/clients/fiber/{id}/provisioning/{action}", produces = "application/x-ndjson")
    @ResponseBody
    ResponseEntity<StreamingResponseBody> changeProvisioning(@PathVariable long id, @PathVariable String action,
                                                            @RequestParam(required = false) UUID token,
                                                            @RequestParam(required = false) String name,
                                                            @RequestParam(required = false) Integer number,
                                                            @RequestParam(required = false) String mac,
                                                            @RequestParam(required = false) String pon,
                                                            @RequestParam(required = false) Integer vlan,
                                                            @RequestParam(required = false) Integer servicePort,
                                                            @RequestParam(required = false) Integer gemPort,
                                                            HttpServletRequest request) {
        String success = switch (action) {
            case "authorize" -> "ONU autorizada na OLT.";
            case "description" -> null;
            case "unregister" -> "ONU descadastrada na OLT.";
            default -> throw new ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND, "Ação inválida.");
        };
        WebAsyncUtils.getAsyncManager(request).getAsyncWebRequest().setTimeout(Duration.ofMinutes(5).toMillis());
        return LoginLinkProgress.stream(json, Long.toString(id), success,
            "Resultado não confirmado. Confira a OLT antes de repetir a operação.",
            progress -> withCancellation(request, id, token,
                "Operação cancelada. Confira na OLT o resultado dos comandos já enviados.", check -> {
                    java.util.function.Consumer<String> report = message -> { check.run(); progress.accept(message); };
                    if ("authorize".equals(action)) {
                        inventory.authorizeOnu(id, name, number, mac, pon, vlan, servicePort, gemPort, report, check);
                    } else {
                        inventory.changeProvisioning(id, "description".equals(action), report);
                    }
                }));
    }

    @PostMapping("/api/clients/fiber/description-batch/preview")
    @ResponseBody
    List<FiberInventory.DescriptionPreview> previewDescriptions(@RequestBody List<Long> ids) {
        validateDescriptionSelection(ids);
        return inventory.previewDescriptions(ids);
    }

    @PostMapping(value = "/api/clients/fiber/description-batch/run", produces = "application/x-ndjson")
    @ResponseBody
    ResponseEntity<StreamingResponseBody> adjustDescriptions(
            @RequestBody List<FiberInventory.DescriptionPreview> confirmed, @RequestParam(required = false) UUID token,
            HttpServletRequest request) {
        List<Long> ids;
        try {
            ids = confirmed.stream().map(row -> Long.parseLong(row.id())).toList();
        } catch (NullPointerException | NumberFormatException ex) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "Seleção inválida.");
        }
        validateDescriptionSelection(ids);
        var eligible = inventory.previewDescriptions(ids).stream().filter(row -> row.reason() == null).toList();
        if (eligible.isEmpty() || !eligible.equals(confirmed.stream().filter(row -> row.reason() == null).toList())) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                "O cadastro mudou. Abra a confirmação novamente.");
        }
        WebAsyncUtils.getAsyncManager(request).getAsyncWebRequest().setTimeout(Duration.ofHours(2).toMillis());
        return LoginLinkProgress.events(json, send -> {
            try {
                withCancellation(request, 0, token,
                    "Operação cancelada. Confira na OLT o resultado dos comandos já enviados.", check ->
                        inventory.adjustDescriptions(eligible, event -> { check.run(); send.accept(event); }));
            } catch (OperationCancelled ex) {
                send.accept(FiberInventory.DescriptionEvent.of("cancelled", ex.getReason(), null));
            }
        });
    }

    private static void validateDescriptionSelection(List<Long> ids) {
        if (ids.size() < 2 || ids.size() > 50 || ids.stream().anyMatch(id -> id == null || id <= 0)
                || new HashSet<>(ids).size() != ids.size()) {
            throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "Seleção inválida.");
        }
    }

    private static void filterOptions(Model model, List<Olt> olts, Set<String> selectedGroups,
                                      Set<String> selectedHosts) {
        var groups = new LinkedHashMap<String, ManagedHost.Choice>();
        olts.forEach(olt -> olt.groups().forEach(group -> groups.putIfAbsent(group.id(), group)));
        model.addAttribute("oltOptions", olts);
        model.addAttribute("groups", groups.values().stream()
            .sorted(Comparator.comparing(ManagedHost.Choice::name, String.CASE_INSENSITIVE_ORDER)).toList());
        model.addAttribute("selectedGroups", selectedGroups);
        model.addAttribute("selectedHosts", selectedHosts);
    }

    private static boolean hasErpLogin(Onu onu) {
        return onu.erpLogin() != null && !onu.erpLogin().isBlank();
    }

    private static String macLabel(Onu onu) {
        return onu.mac() == null || onu.mac().isBlank() ? onu.serialNumber() : onu.mac();
    }

    private static String macSearch(String value) {
        return normalize(value).replaceAll("[:.\\-\\s]", "");
    }

    private static String normalize(String value) {
        return value == null ? "" : ACCENTS.matcher(Normalizer.normalize(value, Normalizer.Form.NFD))
            .replaceAll("").toLowerCase(Locale.ROOT);
    }
}
