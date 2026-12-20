package br.com.scriptping.accesspoint;

import br.com.scriptping.client.radio.RadioClientAssessmentTask;
import br.com.scriptping.equipment.EquipmentConnectionFailure;
import br.com.scriptping.ixc.LoginLinkProgress;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@Controller
public class AccessPointRefreshController {
    private final RadioClientAssessmentTask assessment;
    private final ObjectMapper json;
    private final ConcurrentHashMap<Key, Operation> operations = new ConcurrentHashMap<>();

    public AccessPointRefreshController(RadioClientAssessmentTask assessment, ObjectMapper json) {
        this.assessment = assessment;
        this.json = json;
    }

    private record Key(String user, String host, UUID token) {}
    private record Event(String state, String message, String timestamp, String progressKey) {
        Event(String state, String message) { this(state, message, Instant.now().toString(), null); }
    }
    private static final class Operation {
        private boolean cancelled;
        private boolean committing;
        synchronized boolean cancel() {
            if (committing) return false;
            cancelled = true;
            return true;
        }
        synchronized void check() {
            if (cancelled) throw new CancellationException();
        }
        synchronized void beginCommit() {
            check();
            committing = true;
        }
    }

    @PostMapping(value = "/api/ap/{id}/refresh/logs", produces = "application/x-ndjson")
    @ResponseBody
    ResponseEntity<StreamingResponseBody> refresh(@PathVariable String id, @RequestParam UUID token,
            HttpServletRequest request) {
        WebAsyncUtils.getAsyncManager(request).getAsyncWebRequest().setTimeout(Duration.ofHours(2).toMillis());
        var key = new Key(request.getUserPrincipal().getName(), id, token);
        return LoginLinkProgress.events(json, send -> {
            var operation = new Operation();
            if (operations.putIfAbsent(key, operation) != null) {
                send.accept(new Event("error", "A operação já está em andamento."));
                return;
            }
            try {
                send.accept(new Event("running", "Iniciando atualização do Access Point."));
                var progress = new RadioClientAssessmentTask.Progress(
                    step -> send.accept(new Event(step.warning() ? "warning" : "running", step.message(), Instant.now().toString(), step.progressKey())),
                    operation::check, operation::beginCommit);
                String result = assessment.refresh(id, UUID.randomUUID().toString(), progress);
                operation.beginCommit();
                send.accept(new Event("success", result));
            } catch (CancellationException ex) {
                send.accept(new Event("cancelled", "Atualização cancelada. O histórico anterior dos clientes foi preservado."));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                send.accept(new Event("cancelled", "Atualização interrompida."));
            } catch (ResponseStatusException ex) {
                send.accept(new Event("error", EquipmentConnectionFailure.reason(ex)));
            } catch (UncheckedIOException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                LoggerFactory.getLogger(getClass()).error("Falha na atualização do AP {}", id, ex);
                send.accept(new Event("error", EquipmentConnectionFailure.reason(ex)));
            } finally {
                operations.remove(key, operation);
            }
        });
    }

    @PostMapping("/api/ap/{id}/refresh/logs/cancel")
    @ResponseBody
    ResponseEntity<Void> cancel(@PathVariable String id, @RequestParam UUID token, HttpServletRequest request) {
        var operation = operations.get(new Key(request.getUserPrincipal().getName(), id, token));
        if (operation == null) return ResponseEntity.notFound().build();
        return operation.cancel() ? ResponseEntity.noContent().build() : ResponseEntity.status(409).build();
    }
}
