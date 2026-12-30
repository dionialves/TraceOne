package br.com.scriptping.availability;

import br.com.scriptping.zabbix.Host;


import java.util.*;
import org.springframework.stereotype.Service;
import static br.com.scriptping.availability.HostAvailabilityService.*;

/** Dashboard views combine published windows or explicit historical ranges. */
@Service
public class AvailabilityDashboard {
    static final List<Integer> MINUTES=java.util.stream.Stream.concat(AvailabilityPeriod.OPTIONS.stream().map(AvailabilityPeriod::minutes), java.util.stream.Stream.of(480)).toList();
    private final AvailabilityQueryService queries;
    public record Row(String id,String name,Metrics metrics,String ip,List<Host.Group> groups,
        String status,boolean fresh,boolean collectorHealthy) {}
    public record View(Report report,List<Row> hosts) {}
    public record Result(List<Host.Group> groups, View view, List<Row> groupRows) {
        public Result(List<Host.Group> groups, View view) { this(groups, view, List.of()); }
    }

    record HostView(String name, View view) {}

    HostView hostView(int minutes, String hostId, Long from, Long to, Integer bucket) {
        return queries.hostView(minutes, hostId, from, to, bucket);
    }

    static final class GroupRows {
        private static final class Total {
            String name;
            AvailabilityCalculation.Observation observation = AvailabilityCalculation.Observation.EMPTY;
            int severity;
        }

        private final Map<String, Total> groups = new LinkedHashMap<>();

        void add(Host host, AvailabilityCalculation.Observation observation, String status) {
            var memberships = new HashSet<String>();
            for (var group : host.groups()) {
                if (!memberships.add(group.id())) continue;
                var total = groups.computeIfAbsent(group.id(), ignored -> new Total());
                total.name = group.name();
                if (host.acknowledgedIcmpProblem()) continue;
                total.observation = total.observation.plus(observation);
                total.severity = Math.max(total.severity, switch (status) {
                    case "CRITICO" -> 2;
                    case "DEGRADADO" -> 1;
                    default -> 0;
                });
            }
        }

        List<Row> rows() {
            return groups.entrySet().stream().map(entry -> {
                var total = entry.getValue();
                var metrics = total.observation.metrics();
                String status = metrics.total() == 0 ? "SEM_DADOS"
                    : total.severity == 2 ? "CRITICO" : total.severity == 1 ? "DEGRADADO" : "NORMAL";
                return new Row(entry.getKey(), total.name, metrics, null, List.of(), status, false, false);
            }).toList();
        }
    }
    public AvailabilityDashboard(AvailabilityQueryService queries) { this.queries=queries; }
    public Result query(int minutes,String groupId) { return queries.query(minutes, groupId); }
    Result query(int minutes, String groupId, boolean groupTable) {
        return queries.query(minutes, groupId, groupTable);
    }
    Result historical(int minutes, String groupId, Long from, Long to, Integer bucket) {
        return historical(minutes, groupId, from, to, bucket, false);
    }
    Result historical(int minutes, String groupId, Long from, Long to, Integer bucket, boolean groupTable) {
        return queries.historical(minutes, groupId, from, to, bucket, groupTable);
    }
}
