package br.com.scriptping.fiber;

import java.util.List;

public record OltReading(List<ScannedOnu> onus, int ponCount, String model, int activePons, List<String> ports) {
    public OltReading(List<ScannedOnu> onus, int ponCount, String model, int activePons) {
        this(onus, ponCount, model, activePons, onus.stream().map(ScannedOnu::pon).distinct().toList());
    }
}
