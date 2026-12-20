package br.com.scriptping.client.radio;

import br.com.scriptping.equipment.EquipmentProvider;
import java.util.*;

/** Captured task data. Contains no sessions, worker, network access or persistence. */
public final class RadioCollection {
    private RadioCollection() {}
    public record Sample(long at, String mac, Map<String, String> raw, List<String> observedLogins) {}
    public record Latency(String mac, long at, Map<String, Object> data) {}
    public record Batch(String id, String host, String hostName, long touchedAt,
                        List<Sample> discovered, List<Sample> samples, List<Latency> tests, EquipmentProvider.Snapshot snapshot,
                        boolean ixcAvailable, Set<String> activeLogins, List<br.com.scriptping.ixc.IxcClient.Login> directory) {
        public Batch(String id, String host, String hostName, long touchedAt, List<Sample> discovered,
                List<Sample> samples, List<Latency> tests, EquipmentProvider.Snapshot snapshot, boolean ixcAvailable) {
            this(id, host, hostName, touchedAt, discovered, samples, tests, snapshot, ixcAvailable, null, List.of());
        }
    }
}
