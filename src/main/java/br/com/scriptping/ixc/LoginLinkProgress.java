package br.com.scriptping.ixc;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

public final class LoginLinkProgress {
    private static final Logger LOG = LoggerFactory.getLogger(LoginLinkProgress.class);

    private LoginLinkProgress() {}

    private record LoginProgress(String state, String message, String timestamp) {}

    public static ResponseEntity<StreamingResponseBody> stream(
            ObjectMapper json, String id, Consumer<Consumer<String>> operation) {
        return stream(json, id, "Login vinculado com sucesso.", "Não foi possível salvar o vínculo.", operation);
    }

    public static ResponseEntity<StreamingResponseBody> stream(
            ObjectMapper json, String id, String success, String failure, Consumer<Consumer<String>> operation) {
        return events(json, send -> {
            try {
                operation.accept(message -> send.accept(loginProgress("running", message)));
                send.accept(loginProgress("success", success));
            } catch (ResponseStatusException ex) {
                send.accept(loginProgress("error", ex.getReason()));
            } catch (UncheckedIOException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                LOG.error("Falha na operação de {}", id, ex);
                send.accept(loginProgress("error", failure));
            }
        });
    }

    public static ResponseEntity<StreamingResponseBody> events(ObjectMapper json, Consumer<Consumer<Object>> operation) {
        StreamingResponseBody body = output -> {
            try {
                operation.accept(event -> {
                    try {
                        output.write(json.writeValueAsBytes(event));
                        output.write('\n');
                        output.flush();
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                });
            } catch (UncheckedIOException ex) {
                throw ex.getCause();
            }
        };
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/x-ndjson"))
            .header("Cache-Control", "no-store")
            .header("X-Accel-Buffering", "no").body(body);
    }

    private static LoginProgress loginProgress(String state, String message) {
        return new LoginProgress(state, message, Instant.now().toString());
    }

}
