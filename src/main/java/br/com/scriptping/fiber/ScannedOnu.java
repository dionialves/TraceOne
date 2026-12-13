package br.com.scriptping.fiber;

import java.math.BigDecimal;
import java.io.IOException;
import java.util.Locale;

public record ScannedOnu(String pon, String number, String description, String mac, BigDecimal rx, String vlan, String operationalState, String serialNumber, String gemPort, String servicePort) {
    public ScannedOnu(String pon, String number, String description, String mac, BigDecimal rx, String vlan,
                      String operationalState, String serialNumber) {
        this(pon, number, description, mac, rx, vlan, operationalState, serialNumber, null, null);
    }

    public void verifyIdentity(String expectedSerial, String expectedMac) throws IOException {
        boolean matches = expectedSerial != null && serialNumber != null
            ? identifier(expectedSerial).equals(identifier(serialNumber))
            : expectedMac != null && mac != null && identifier(expectedMac).equals(identifier(mac));
        if (!matches) throw new OnuChangeSession.SafeFailure("A ONU encontrada na posição tem outro identificador. Atualize a OLT.");
    }

    private static String identifier(String value) {
        return value.strip().replaceAll("[:.\\-]", "").toUpperCase(Locale.ROOT);
    }

    public String index() { return pon + ":" + number; }
}
