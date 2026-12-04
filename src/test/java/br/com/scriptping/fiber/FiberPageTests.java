package br.com.scriptping.fiber;

import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(FiberController.class)
@WithMockUser(roles = "ADMIN")
class FiberPageTests {
    @Autowired MockMvc mvc;
    @MockitoBean FiberInventory inventory;

    @Test void rendersImportPanelAndFilteredClients() throws Exception {
        var olt = new FiberInventory.Olt("42", "Datacom", "192.0.2.42", null, "Ainda não realizada");
        when(inventory.olts()).thenReturn(List.of(olt));
        when(inventory.olt("42")).thenReturn(olt);
        when(inventory.candidates(List.of(olt)))
            .thenReturn(List.of(new FiberInventory.HostOption("43", "OLT <nova>", "192.0.2.43")));
        when(inventory.clients()).thenReturn(List.of(
            new FiberInventory.Onu("42", "1.7", null, new BigDecimal("-23.12"),
                "João", "1/1/1", "300", true, "UP", "DACMED8CF2E5"),
            new FiberInventory.Onu("42", "1.8", null, null, "Maria", "1/1/1", null, false, null, null)));

        mvc.perform(get("/olt")).andExpect(status().isOk())
            .andExpect(content().string(containsString("id=\"olt-dialog\"")))
            .andExpect(content().string(containsString("OLT &lt;nova&gt;")));
        mvc.perform(get("/olt/42")).andExpect(status().isOk())
            .andExpect(content().string(containsString("/clientes/fibra?oltId=42")))
            .andExpect(content().string(containsString("/olt/42/escanear")));
        mvc.perform(get("/clientes/fibra").param("oltId", "42").param("search", "dacmed8cf2e5"))
            .andExpect(status().isOk())
            .andExpect(content().string(containsString(">DACMED8CF2E5</td>")))
            .andExpect(content().string(containsString(">UP</td>")))
            .andExpect(content().string(not(containsString("Serial GPON"))))
            .andExpect(content().string(not(containsString("Maria"))));
    }

    @Test void reportsScanResultsOnTheOltPanel() throws Exception {
        when(inventory.scan("42")).thenReturn(new FiberInventory.ScanResult(3, 1, 2));
        mvc.perform(post("/olt/42/escanear").with(csrf())).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/olt/42"))
            .andExpect(flash().attribute("notice", "3 ONUs encontradas, 1 incluídas e 2 atualizadas."));
    }

    @Test void returnsToOltPanelWhenScanFailsUnexpectedly() throws Exception {
        when(inventory.scan("42")).thenThrow(new IllegalStateException("falha simulada"));
        mvc.perform(post("/olt/42/escanear").with(csrf())).andExpect(status().is3xxRedirection())
            .andExpect(redirectedUrl("/olt/42"))
            .andExpect(flash().attributeExists("error"));
    }
}
