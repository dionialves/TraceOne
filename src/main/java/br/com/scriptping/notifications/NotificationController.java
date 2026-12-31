package br.com.scriptping.notifications;

import br.com.scriptping.security.UserPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@Controller
public class NotificationController {
    private final NotificationService service;

    public NotificationController(NotificationService service) {
        this.service = service;
    }

    @GetMapping("/api/notifications")
    @ResponseBody
    public NotificationService.Inbox inbox(@AuthenticationPrincipal UserPrincipal user,
            @RequestParam(defaultValue = "false") boolean all,
            @RequestParam(defaultValue = "false") boolean summary,
            @RequestParam(defaultValue = "9223372036854775807") long before,
            @RequestParam(defaultValue = "0") long after) {
        return service.inbox(user.id(), all, before, after, summary);
    }

    @PutMapping("/api/notifications/settings")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void save(@AuthenticationPrincipal UserPrincipal user, @RequestBody NotificationService.Preferences preferences) {
        if (!preferences.valid()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        service.save(user.id(), preferences);
    }

    @PostMapping("/api/notifications/{id}/read")
    @ResponseBody
    public java.util.Map<String, Long> read(@AuthenticationPrincipal UserPrincipal user, @PathVariable long id,
                     @RequestParam(defaultValue = "false") boolean all) {
        service.read(user.id(), id, all);
        return java.util.Map.of("unread", service.unreadCount(user.id()));
    }
}
