package br.com.scriptping.fiber;

import br.com.scriptping.scheduling.ScheduledTask;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class OltRefreshTask implements ScheduledTask {
    private static final Logger LOG = LoggerFactory.getLogger(OltRefreshTask.class);

    private final FiberInventory inventory;

    OltRefreshTask(FiberInventory inventory) {
        this.inventory = inventory;
    }

    @Override public String key() { return "olt-refresh"; }

    @Override public String label() { return "Atualizar OLTs e ONUs"; }

    @Override
    public Outcome execute(Map<String, String> parameters) throws InterruptedException {
        return refresh(parameters, detail -> {});
    }

    @Override
    public Outcome execute(Map<String, String> parameters, Context context) throws InterruptedException {
        return refresh(parameters, context.report());
    }

    private Outcome refresh(Map<String, String> parameters, Consumer<Detail> report) throws InterruptedException {
        validate(parameters);
        var olts = inventory.olts();
        if (olts.isEmpty()) return Outcome.completed("Nenhuma OLT cadastrada para atualizar.");

        int completed = 0;
        long onusFound = 0;
        for (var olt : olts) {
            checkInterrupted();
            report.accept(new Detail(olt.id(), olt.name(), "RUNNING", "Atualizando OLT e ONUs."));
            Detail detail;
            try {
                var result = inventory.scan(olt.id());
                checkInterrupted();
                completed++;
                onusFound += result.found();
                detail = new Detail(olt.id(), olt.name(), "COMPLETED",
                    "%d ONUs encontradas, %d incluídas e %d atualizadas."
                        .formatted(result.found(), result.added(), result.updated()));
            } catch (RuntimeException ex) {
                checkInterrupted();
                LOG.warn("Falha na atualização agendada da OLT {}", olt.id(), ex);
                String message = ex instanceof ResponseStatusException response && response.getReason() != null
                    ? response.getReason() : "Falha ao atualizar a OLT e suas ONUs.";
                detail = new Detail(olt.id(), olt.name(), "FAILED", message);
            }
            report.accept(detail);
        }

        if (completed == 0) {
            throw new IllegalStateException("Nenhuma OLT foi atualizada. Consulte os detalhes por OLT.");
        }
        int failed = olts.size() - completed;
        return new Outcome(failed > 0, "%d OLTs atualizadas, %d com falha e %d ONUs encontradas."
            .formatted(completed, failed, onusFound));
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
}
