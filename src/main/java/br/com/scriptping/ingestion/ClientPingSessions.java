package br.com.scriptping.ingestion;

import br.com.scriptping.IpAddress;
import br.com.scriptping.collector.proto.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Short-lived client probes. Raw samples use normal ingestion/cleanup, never host history. */
@Component
public class ClientPingSessions {
    public static final String PREFIX = "client-live:";
    private static final long LEASE_MS = 15000;
    private static final int COLLECTOR_MAX_TARGETS = 10000;
    public record Point(long at, Double latency, Double loss, String status) {}
    public record View(String id, String ip, long startedAt, List<Point> samples) {}
    private static final class Session {
        final String id = PREFIX + UUID.randomUUID(), host, owner, ip;
        long startedAt;
        long expiresAt;
        long endsAt = Long.MAX_VALUE;
        boolean finished;
        boolean groupProbe;
        int packetLimit;
        final NavigableMap<Long, Point> samples = new TreeMap<>();
        Session(String host, String owner, String ip, long now) {
            this.host = host; this.owner = owner; this.ip = ip; startedAt = now; expiresAt = now + LEASE_MS;
        }
        View view() { return new View(id, ip, startedAt, List.copyOf(samples.values())); }
    }
    private final Map<String, Session> sessions = new HashMap<>();
    public record GroupRun(String id, long startedAt, Map<String, String> probes) {}
    private record GroupLease(String group, String owner, GroupRun run, long expiresAt) {}
    private final Map<String, GroupLease> groupRuns = new LinkedHashMap<>();
    private long revision;

    synchronized GroupRun startGroup(String group, String owner, Map<String, String> targets, long activeHosts) {
        long now = System.currentTimeMillis();
        expire(now);
        long activeProbes = activeProbeCount();
        if (!targets.isEmpty() && activeHosts + activeProbes + targets.size() > COLLECTOR_MAX_TARGETS)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "O coletor não tem capacidade disponível para testar todos os hosts deste grupo.");
        var probes = new LinkedHashMap<String, String>();
        targets.forEach((host, ip) -> {
            var session = new Session(host, owner, ip, now);
            session.groupProbe = true;
            sessions.put(session.id, session);
            probes.put(host, session.id);
        });
        var run = new GroupRun(UUID.randomUUID().toString(), now, Map.copyOf(probes));
        groupRuns.put(run.id(), new GroupLease(group, owner, run, now + LEASE_MS));
        if (!probes.isEmpty()) revision++;
        return run;
    }

    public synchronized GroupRun readGroup(String id, String group, String owner) {
        long now = System.currentTimeMillis();
        expire(now);
        var lease = groupRuns.get(id);
        if (lease == null || !lease.group().equals(group) || !lease.owner().equals(owner))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Sessão de ping encerrada. Inicie o ping novamente.");
        groupRuns.put(id, new GroupLease(group, owner, lease.run(), now + LEASE_MS));
        for (String probe : lease.run().probes().values()) sessions.get(probe).expiresAt = now + LEASE_MS;
        return lease.run();
    }

    public synchronized boolean stopGroup(String id, String group, String owner) {
        var lease = groupRuns.get(id);
        if (lease == null || !lease.group().equals(group) || !lease.owner().equals(owner)) return false;
        groupRuns.remove(id);
        removeGroupProbes(lease);
        return !lease.run().probes().isEmpty();
    }

    private long activeProbeCount() {
        return sessions.values().stream().filter(s -> !s.finished).count();
    }

    private void removeGroupProbes(GroupLease lease) {
        for (String probe : lease.run().probes().values()) sessions.remove(probe);
        if (!lease.run().probes().isEmpty()) revision++;
    }

    synchronized List<HostConfig> configurations(long interval, long timeout, double limit, int continuousTargets) {
        expire(System.currentTimeMillis());
        long excess = continuousTargets + activeProbeCount() - COLLECTOR_MAX_TARGETS;
        // Preserve the continuous inventory and existing client probes if the collector fills during a run.
        for (var runs = groupRuns.values().iterator(); excess > 0 && runs.hasNext();) {
            var lease = runs.next();
            int probes = lease.run().probes().size();
            if (probes == 0) continue;
            removeGroupProbes(lease);
            runs.remove();
            excess -= probes;
        }
        return configurations(interval, timeout, limit);
    }

    public static boolean isIpv4(String ip) {
        return IpAddress.isValid(ip) && !ip.contains(":")
            && Arrays.stream(ip.split("\\.")).allMatch(part -> part.equals("0") || !part.startsWith("0"));
    }
    public synchronized View start(String host, String owner, String ip) {
        if (!isIpv4(ip))
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "IPv4 válido não encontrado no IXC.");
        expire(System.currentTimeMillis());
        if (sessions.values().stream().filter(s -> !s.groupProbe).count() >= 256) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Limite de diagnósticos simultâneos atingido.");
        var session = new Session(host, owner, ip, System.currentTimeMillis());
        sessions.put(session.id, session); revision++;
        return session.view();
    }
    public synchronized View startWindow(String host, String owner, String ip, long startedAt, long endsAt) {
        var view = start(host, owner, ip);
        var session = sessions.get(view.id());
        session.startedAt = startedAt;
        session.endsAt = endsAt;
        session.expiresAt = endsAt + 300000;
        return session.view();
    }
    public synchronized View startPackets(String host, String owner, String ip, int packets, long deadline) {
        if (!Set.of(5, 10, 30, 60).contains(packets))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Selecione 5, 10, 30 ou 60 pacotes.");
        var view = startWindow(host, owner, ip, System.currentTimeMillis(), deadline);
        sessions.get(view.id()).packetLimit = packets;
        return view;
    }
    public synchronized View read(String id, String host, String owner) {
        expire(System.currentTimeMillis());
        var session = owned(id, host, owner);
        if (session.endsAt == Long.MAX_VALUE) session.expiresAt = System.currentTimeMillis() + LEASE_MS;
        return session.view();
    }
    public synchronized void stop(String id, String host, String owner) {
        var session = sessions.get(id);
        if (session == null) return;
        owned(id, host, owner); sessions.remove(id); revision++;
    }
    private Session owned(String id, String host, String owner) {
        var session = sessions.get(id);
        if (session == null || !session.host.equals(host) || !session.owner.equals(owner))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Sessão de ping encerrada.");
        return session;
    }
    synchronized void expire(long now) {
        groupRuns.values().removeIf(lease -> lease.expiresAt() <= now);
        for (var session : sessions.values()) {
            if (!session.finished && session.endsAt <= now) { session.finished = true; revision++; }
        }
        if (sessions.values().removeIf(s -> s.expiresAt <= now)) revision++;
    }
    synchronized long revision() { expire(System.currentTimeMillis()); return revision; }
    synchronized List<HostConfig> configurations(long interval, long timeout, double limit) {
        expire(System.currentTimeMillis());
        return sessions.values().stream().filter(s -> !s.finished).map(s -> HostConfig.newBuilder().setHostId(s.id).setTarget(s.ip)
            .setIntervalMs(s.endsAt == Long.MAX_VALUE ? interval : 1000).setTimeoutMs(s.endsAt == Long.MAX_VALUE ? timeout : 1500).setMaxPackets(s.packetLimit).setEnabled(true).setLatencyLimitMs(limit).build()).toList();
    }
    synchronized void accept(List<Batch> batches) {
        expire(System.currentTimeMillis());
        for (var batch : batches) for (var result : batch.getResultsList()) {
            var s = sessions.get(result.getHostId());
            long at = result.getScheduledAt() / 1000000;
            if (s == null || s.groupProbe || !s.ip.equals(result.getTarget()) || at < s.startedAt || at >= s.endsAt
                || at > System.currentTimeMillis() + 60000 || result.getRttNs() < 0
                || (s.samples.size() >= 120 && at < s.samples.firstKey())) continue;
            if (s.packetLimit > 0 && (result.getStatus() == Status.SKIPPED
                || (s.samples.size() >= s.packetLimit && !s.samples.containsKey(at)))) continue;
            boolean success = result.getStatus() == Status.SUCCESS;
            boolean loss = result.getStatus() == Status.TIMEOUT || result.getStatus() == Status.ICMP_ERROR;
            s.samples.put(at, new Point(at, success ? result.getRttNs() / 1000000d : null,
                success ? Double.valueOf(0) : loss ? Double.valueOf(100) : null, result.getStatus().name()));
            if (s.packetLimit > 0 && s.samples.size() >= s.packetLimit && !s.finished) {
                s.finished = true; revision++;
            }
            while (s.samples.size() > 120) s.samples.pollFirstEntry();
        }
    }
}
