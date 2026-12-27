package br.com.scriptping.availability;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
public class DashboardController {

    @GetMapping("/mapas")
    public String maps() { return "maps"; }

    @GetMapping("/")
    public String home() {
        return "redirect:/disponibilidade";
    }

    @GetMapping("/dashboard/agregacao")
    public String aggregation() {
        return "aggregation-dashboard";
    }

    @GetMapping({"/dashboard", "/disponibilidade"})
    public String availability(@RequestParam(defaultValue = "") String groupId,
        @RequestParam(defaultValue = "") String hostId, Model model) {
        model.addAttribute("hostView", !hostId.isBlank());
        model.addAttribute("groupTable", hostId.isBlank() && groupId.isBlank());
        return "availability";
    }
}
