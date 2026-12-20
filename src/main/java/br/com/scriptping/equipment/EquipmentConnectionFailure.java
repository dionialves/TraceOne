package br.com.scriptping.equipment;

import com.jcraft.jsch.JSchAlgoNegoFailException;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.JSchHostKeyException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;
import javax.net.ssl.SSLException;
import org.springframework.web.server.ResponseStatusException;

/** Safe diagnostics: never forward raw device responses or exception messages to the UI. */
public final class EquipmentConnectionFailure {
    private EquipmentConnectionFailure() {}

    public static String transportReason(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = cause.getMessage() == null ? "" : cause.getMessage().toLowerCase(Locale.ROOT);
            if (cause instanceof JSchAlgoNegoFailException)
                return "Não há algoritmo SSH compatível entre o TraceOne e o equipamento.";
            if (cause instanceof JSchHostKeyException)
                return "Não foi possível validar a chave de identidade SSH do equipamento.";
            if (cause instanceof JSchException && (message.startsWith("auth fail") || message.startsWith("auth cancel")))
                return "Autenticação SSH rejeitada. Verifique usuário, senha e permissões.";
            if (cause instanceof NoRouteToHostException || cause instanceof UnknownHostException
                    || cause instanceof SocketException && (message.contains("network is unreachable") || message.contains("no route to host")))
                return "Endereço do equipamento inacessível a partir do servidor TraceOne.";
            if (cause instanceof SocketTimeoutException
                    || (cause instanceof IOException || cause instanceof JSchException)
                        && (message.contains("timed out") || message.startsWith("timeout") || message.contains("timeout:")
                            || message.startsWith("tempo limite") || message.equals("api deadline exceeded")))
                return "Tempo limite de comunicação excedido (timeout).";
            if ((cause instanceof SocketException || cause instanceof JSchException) && message.contains("connection refused"))
                return "Conexão recusada (connection refused).";
            if (cause instanceof ConnectException)
                return "Não foi possível abrir a conexão TCP.";
            if (cause instanceof SSLException)
                return "Falha na negociação TLS ou na validação do certificado.";
            if (cause instanceof EOFException || cause instanceof SocketException && (message.contains("reset") || message.contains("broken pipe"))
                    || cause instanceof IOException && message.equals("api connection closed"))
                return "Conexão encerrada inesperadamente pelo equipamento ou pela rede.";
            if (cause instanceof SocketException && (message.contains("permission denied") || message.contains("operation not permitted")))
                return "A comunicação foi bloqueada por uma restrição do sistema operacional.";
            if (cause instanceof SocketException)
                return "Falha na comunicação TCP com o equipamento.";
            if (cause instanceof IOException && message.equals("ssh command failed"))
                return "O equipamento não executou o comando SSH solicitado.";
            if (cause instanceof IllegalStateException && message.equals("não foi possível abrir a senha do equipamento. verifique o arquivo de proteção."))
                return "Não foi possível abrir a senha do equipamento. Verifique o arquivo de proteção.";
        }
        return null;
    }

    public static String reason(Throwable error) {
        if (error instanceof ResponseStatusException status && status.getReason() != null && !status.getReason().isBlank())
            return status.getReason();
        String transport = transportReason(error);
        if (transport != null) return transport;
        if (error instanceof ResponseStatusException status)
            return "Falha na consulta ao equipamento (HTTP " + status.getStatusCode().value() + ").";
        return "Erro interno durante a atualização do equipamento (" + error.getClass().getSimpleName() + ").";
    }

    public static String describeTransport(Throwable error, String protocol, int port, String fallback) {
        String detail = transportReason(error);
        return protocol + " na porta " + port + ": " + (detail == null ? fallback : detail);
    }
}
