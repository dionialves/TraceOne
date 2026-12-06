package br.com.scriptping.ipam;

import br.com.scriptping.ipam.EquipmentAddressReaders.Address;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EquipmentAddressReadersTests {
    @Test
    void vsolutionSeparatesManagementAddressesAndDeduplicatesConfiguredPorts() {
        var inventory = EquipmentAddressReaders.vsolution("""
            !
            hostname OLT-EXEMPLO
            !
            interface aux
            ip address 192.0.2.100 255.255.255.0
            exit
            !
            vlan 632
            exit
            interface vlan 632
            ip address 198.51.100.42/24
            interface aux
            exit
            !
            interface gigabitethernet 0/1
            switchport hybrid vlan 632 tagged
            exit
            !
            interface epon 0/1
            exit
            interface epon 0/1
            exit
            !
            """);

        assertThat(inventory.addresses()).containsExactly(
            new Address("aux", "192.0.2.100/24", null),
            new Address("vlan 632", "198.51.100.42/24", 632));
        assertThat(inventory.physicalPorts()).containsExactly("gigabitethernet 0/1", "epon 0/1");
    }

    @Test
    void vsolutionRejectsAnUnrecognizedInventory() {
        assertThatThrownBy(() -> EquipmentAddressReaders.vsolution("!\nhostname OLT-EXEMPLO\n!"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ciscoUsesEncapsulationVidAndKeepsSecondaryAddresses() {
        var vlans = EquipmentAddressReaders.ciscoVlans("""
            GigabitEthernet2/3.5432 is down, line protocol is down (notconnect)
              Encapsulation 802.1Q Virtual LAN, Vlan ID  2339.
            Vlan14 is up, line protocol is up
              Encapsulation ARPA
            Loopback0 is up, line protocol is up
            """);
        assertThat(EquipmentAddressReaders.cisco("""
            GigabitEthernet2/3.5432 is down, line protocol is down
              Internet address is 192.0.2.17/24
              Secondary address 198.51.100.18/27
            Loopback0 is up, line protocol is up
              Internet address is 203.0.113.2/32
            """, vlans, false)).containsExactly(
                new Address("GigabitEthernet2/3.5432", "192.0.2.17/24", 2339),
                new Address("GigabitEthernet2/3.5432", "198.51.100.18/27", 2339),
                new Address("Loopback0", "203.0.113.2/32", null));
        assertThat(EquipmentAddressReaders.cisco("""
            Vlan14 is up, line protocol is up
              Global unicast address(es):
                2001:DB8:14::2, subnet is 2001:DB8:14::/64
            """, vlans, true)).containsExactly(new Address("Vlan14", "2001:DB8:14::2/64", 14));
    }

    @Test
    void datacomUsesLogicalVidAndKeepsIpv6ContinuationOnItsOwnInterface() {
        assertThat(EquipmentAddressReaders.datacom("""
            Type Codes: P - primary, S - secondary, V - VRRP virtual address
            VRF-name Interface-name Logical-interface Address Type State
            ----------------------------------------------------------
            global mgmt 1/1/1 mgmt-1/1/1 192.0.2.2/24 P active
            CLIENT GERENCIA l3-vlan 632 198.51.100.2/30 P active
            """, false)).containsExactly(
                new Address("mgmt 1/1/1", "192.0.2.2/24", null),
                new Address("GERENCIA", "198.51.100.2/30", 632));
        assertThat(EquipmentAddressReaders.datacom("""
            Interface-name Logical-interface Address Scope State
            GERENCIA l3-vlan 632 fe80::2/64 link-local active
                                 2001:db8::2/64 global active
            loopback 0 loopback 0 2001:db8:1::1/128 global active
            """, true)).containsExactly(
                new Address("GERENCIA", "fe80::2/64", 632),
                new Address("GERENCIA", "2001:db8::2/64", 632),
                new Address("loopback 0", "2001:db8:1::1/128", null));
    }

    @Test
    void digistarKeepsInBandVlanSeparateFromOutOfBandManagement() {
        assertThat(EquipmentAddressReaders.digistar("""
            OLT-01-141>interface show
              Address          VLAN  MAC                Type
              192.168.10.1/24        40:bf:17:30:06:cc  out-of-band
              10.20.12.45/24   604   40:bf:17:30:06:cd  in-band
            OLT-01-141>
            """)).containsExactly(
                new Address("out-of-band", "192.168.10.1/24", null),
                new Address("in-band VLAN 604", "10.20.12.45/24", 604));
        assertThatThrownBy(() -> EquipmentAddressReaders.digistar("Unknown command")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void airOsDiscoversOnlyUnambiguousBridgeVlansAndKeepsInterfaceAddresses() {
        var vlans = EquipmentAddressReaders.airOsVlans("""
            VLAN Dev name | VLAN ID
            Name-Type: VLAN_NAME_TYPE_RAW_PLUS_VID_NO_PAD
            eth0.100 | 100 | eth0
            ath0.100 | 100 | ath0
            eth0.200 | 200 | eth0
            """, """
            bridge name     bridge id               STP enabled     interfaces
            br0             8000.000000000000       no              eth0.100
                                                                    ath0.100
            br1             8000.000000000001       no              eth0.200
                                                                    ath0
            """);
        assertThat(EquipmentAddressReaders.airOs("""
            1: lo: <LOOPBACK,UP> mtu 65536
                inet 127.0.0.1/8 scope host lo
            2: eth0.200@eth0: <BROADCAST,UP> mtu 1500
                inet 192.0.2.2/25 scope global eth0.200
            3: br0: <BROADCAST,UP> mtu 1500
                inet6 2001:db8::3/64 scope global
            4: br1: <BROADCAST,UP> mtu 1500
                inet 198.51.100.2/24 scope global br1
            """, vlans, false)).containsExactly(
                new Address("eth0.200", "192.0.2.2/25", 200),
                new Address("br0", "2001:db8::3/64", 100),
                new Address("br1", "198.51.100.2/24", null));
        assertThat(EquipmentAddressReaders.airOs("""
            br0       Link encap:Ethernet  HWaddr 00:11:22:33:44:55
                      inet addr:192.0.2.5 Bcast:192.0.2.127 Mask:255.255.255.128
                      inet6 addr: 2001:db8::5/64 Scope:Global
            """, Map.of(), true)).containsExactly(
                new Address("br0", "192.0.2.5/25", null),
                new Address("br0", "2001:db8::5/64", null));
    }

    @Test
    void mimosaReportsManagementVidOnlyWhenEnabled() throws Exception {
        var json = new ObjectMapper();
        var dashboard = json.readTree("""
            {"config":{"ManagementIP":{"IPAddress":"192.0.2.7","Netmask":"255.255.255.240"},
                        "ManagementVLAN":{"EnableVLAN":0,"VLANId":"632","RemoteEnableVLAN":1,"RemoteVLANId":633}}}
            """);
        assertThat(MimosaManagement.read(dashboard, null))
            .isEqualTo(new MimosaManagement.Reading(new Address("Gerência", "192.0.2.7/28", null), true));
        assertThat(MimosaManagement.read(json.createObjectNode(), """
            <input name="IPAddress" value="192.0.2.7">
            <input name="Netmask" value="255.255.255.240">
            <input type="hidden" name="ManagementVlanEnable" value="0">
            <input type="checkbox" name="ManagementVlanEnable" value="1" checked>
            <input name="ManagementVlanID" value="632">
            """)).isEqualTo(new MimosaManagement.Reading(new Address("Gerência", "192.0.2.7/28", 632), true));
    }

    @Test
    void mimosaPrefersCurrentDhcpValuesAndLeavesUnreportedVlanUnknown() throws Exception {
        var dashboard = new ObjectMapper().readTree("""
            {"realtime":{"device_info":{"LocalIpAddr":"198.51.100.19"}},
             "config":{"NetworkConfig":{"ManagementIP":{"IpAddr":"192.0.2.7","SubnetMask":"255.255.255.0"}},
                       "VLANManagement":{"ID":"632"}}}
            """);
        assertThat(MimosaManagement.read(dashboard, null).address()).isNull();
        assertThat(MimosaManagement.read(dashboard, """
            <div><label>IP Address</label><span>Current: 198.51.100.19</span></div>
            <div><label>Netmask</label><span>Current: 255.255.255.240</span></div>
            """)).isEqualTo(new MimosaManagement.Reading(new Address("Gerência", "198.51.100.19/28", null), false));
        assertThat(MimosaManagement.read(new ObjectMapper().readTree("""
            {"config":{"NetworkConfig":{"ManagementIP":{"IpAddr":"192.0.2.7","PrefixLength":28},
                       "ManagementVLAN":{"Enable":true,"ID":632}}}}
            """), null)).isEqualTo(new MimosaManagement.Reading(new Address("Gerência", "192.0.2.7/28", 632), true));
    }
}
