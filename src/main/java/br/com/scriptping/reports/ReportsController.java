package br.com.scriptping.reports;

import br.com.scriptping.hosts.HostRepository;
import br.com.scriptping.security.UserPrincipal;
import java.time.Instant;
import java.time.LocalDateTime;
import org.springframework.format.annotation.DateTimeFormat;
import java.time.ZoneId;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

@Controller
class ReportsController {
    private final HostRepository hosts;
    private final ZoneId zone;
    private final OutageReport outages;
    private final OfflineOnuReport offlineOnus;
    private final OfflineRadioReport offlineRadio;

    ReportsController(HostRepository hosts, OutageReport outages, OfflineOnuReport offlineOnus, OfflineRadioReport offlineRadio, @Value("${spring.jackson.time-zone:America/Sao_Paulo}") String zone) {
        this.hosts = hosts;
        this.outages = outages;
        this.offlineOnus = offlineOnus;
        this.offlineRadio = offlineRadio;
        this.zone = ZoneId.of(zone);
    }

    record Row(String name, int retention, long saved, Long lastBackup, String lastBackupLabel) {}

    record Summary(List<Row> rows, long saved, long withoutBackup) {}

    @GetMapping("/relatorios")
    String page(Model model, Authentication authentication) {
        model.addAttribute("reportGroups", ReportCatalog.available(authentication));
        if (ReportCatalog.BACKUP_SUMMARY.permitted(authentication)) {
            model.addAttribute("summary", summary());
        }
        return "reports";
    }

    @GetMapping(value = "/relatorios/resumo-backup/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    ResponseEntity<byte[]> download(Authentication authentication) {
        if (!ReportCatalog.BACKUP_SUMMARY.permitted(authentication)) {
            throw new AccessDeniedException("Acesso não permitido.");
        }
        return attachment(BackupSummaryPdf.render(summary(), issuance(authentication)));
    }

    @GetMapping(value = "/relatorios/indisponibilidade", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<OutageReport.Result> outages(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime inicio,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime fim,
        @RequestParam(defaultValue = "NAME") OutageReport.Sort ordem,
        @RequestParam(defaultValue = "false") boolean decrescente) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(outages.generate(inicio, fim, ordem, decrescente));
    }

    @GetMapping(value = "/relatorios/indisponibilidade/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    ResponseEntity<byte[]> outagePdf(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime inicio,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime fim,
        @RequestParam(defaultValue = "NAME") OutageReport.Sort ordem,
        @RequestParam(defaultValue = "false") boolean decrescente,
        Authentication authentication) {
        var result = outages.generate(inicio, fim, ordem, decrescente);
        return attachment(OutageReport.pdf(result, issuance(authentication)));
    }

    @GetMapping(value = "/relatorios/onus-offline", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<OfflineOnuReport.Result> offlineOnus() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(offlineOnus.generate(Instant.now()));
    }

    @GetMapping(value = "/relatorios/onus-offline/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    ResponseEntity<byte[]> offlineOnuPdf(Authentication authentication) {
        var issuance = issuance(authentication);
        return attachment(OfflineOnuReport.pdf(offlineOnus.generate(issuance.instant()), issuance));
    }

    @GetMapping(value = "/relatorios/clientes-radio-offline", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<OfflineRadioReport.Result> offlineRadio() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(offlineRadio.generate(Instant.now()));
    }

    @GetMapping(value = "/relatorios/clientes-radio-offline/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    ResponseEntity<byte[]> offlineRadioPdf(Authentication authentication) {
        var issuance = issuance(authentication);
        return attachment(OfflineRadioReport.pdf(offlineRadio.generate(issuance.instant()), issuance));
    }

    private ReportPdf.Issuance issuance(Authentication authentication) {
        String user = authentication.getPrincipal() instanceof UserPrincipal principal
            ? principal.name() : authentication.getName();
        return new ReportPdf.Issuance(Instant.now(), zone, user);
    }

    private ResponseEntity<byte[]> attachment(ReportPdf.Document pdf) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition.attachment().filename(pdf.filename()).build().toString())
            .body(pdf.content());
    }

    private Summary summary() {
        var rows = hosts.backupSummary().stream().map(host -> new Row(host.name(), host.retention(),
            host.saved(), host.lastBackup(), host.lastBackup() == null ? "Sem backup"
                : ReportPdf.date(Instant.ofEpochMilli(host.lastBackup()), zone))).toList();
        return new Summary(rows, rows.stream().mapToLong(Row::saved).sum(),
            rows.stream().filter(host -> host.saved() == 0).count());
    }
}
