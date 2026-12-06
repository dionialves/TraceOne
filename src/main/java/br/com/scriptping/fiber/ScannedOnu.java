package br.com.scriptping.fiber;

import java.math.BigDecimal;

public record ScannedOnu(String pon, String number, String description, String mac, BigDecimal rx, String vlan, String operationalState, String serialNumber) {
    public String index() { return pon + ":" + number; }
}
