package br.com.scriptping.client.radio;

import br.com.scriptping.ixc.LoginLinkProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

@Controller
public class RadioClientController {
    private final RadioClientService clients;
    private final ObjectMapper json;

    public RadioClientController(RadioClientService clients, ObjectMapper json) {
        this.clients = clients;
        this.json = json;
    }
    @GetMapping("/clientes/radio") public String page(Model model) {
        model.addAttribute("historyPageSize", RadioClientService.HISTORY_PAGE_SIZE);
        model.addAttribute("erpConfigured", clients.erpConfigured());
        return "radio-clients";
    }
    @GetMapping("/api/clients/radio") @ResponseBody
    public Object list() { return clients.list(); }
    @GetMapping("/api/clients/radio/{id}/history") @ResponseBody
    public Object history(@PathVariable String id, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "observed") String sort,
            @RequestParam(defaultValue = "descending") String direction) {
        return org.springframework.http.ResponseEntity.ok().header("X-Total-Count", Long.toString(clients.historyCount(id)))
            .body(clients.history(id, page, sort, "descending".equals(direction)));
    }
    public record Deletion(List<String> ids) {}
    @PostMapping("/api/clients/radio/excluir") @ResponseBody
    public Map<String, Integer> delete(@RequestBody Deletion request) {
        return Map.of("deleted", clients.delete(request.ids()));
    }
    @PostMapping(value = "/api/clients/radio/{id}/login", produces = "application/x-ndjson")
    @ResponseBody
    public ResponseEntity<StreamingResponseBody> linkLogin(@PathVariable String id, @RequestParam String login) {
        return LoginLinkProgress.stream(json, id, progress -> clients.linkLogin(id, login, progress));
    }

    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class) @ResponseBody
    public org.springframework.http.ResponseEntity<?> error(org.springframework.web.server.ResponseStatusException error) {
        return org.springframework.http.ResponseEntity.status(error.getStatusCode())
            .body(Map.of("message", Objects.requireNonNullElse(error.getReason(), "Operação indisponível.")));
    }
}

