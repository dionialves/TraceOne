package br.com.scriptping.reports;

import java.util.Comparator;
import java.util.List;
import org.springframework.security.core.Authentication;

final class ReportCatalog {
    private static final Category BACKUP = new Category("backup", "Backup", "download",
        "Acompanhe o armazenamento e a retenção dos backups dos equipamentos.");

    static final Report BACKUP_SUMMARY = new Report("resumo-backup", "Resumo de backup",
        "Retenção, quantidade de cópias armazenadas e último backup dos hosts.",
        BACKUP, "file", "backup-summary-dialog", "backupReportDialog", "ROLE_ADMIN", 10);

    private static final Category MONITORING = new Category("monitoramento", "Monitoramento", "activity",
        "Investigue a indisponibilidade dos pontos monitorados.");

    static final Report OUTAGES = new Report("indisponibilidade", "Indisponibilidade por POP",
        "Grupos e hosts com pelo menos 30 perdas de ping em um minuto.",
        MONITORING, "file", "outage-report-dialog", "outageReportDialog", "ROLE_ADMIN", 20);

    private static final Category FIBER = new Category("rede-fibra", "Rede de Fibra", "network",
        "Acompanhe a situação das ONUs cadastradas nas OLTs.");

    static final Report OFFLINE_ONUS = new Report("onus-offline", "ONUs offline",
        "ONUs offline na última coleta e quantidade de dias desde a primeira leitura DOWN.",
        FIBER, "file", "offline-onu-dialog", "offlineOnuDialog", "ROLE_ADMIN", 30);

    private static final Category RADIO = new Category("rede-radio", "Rede de Rádio", "radio-tower",
        "Acompanhe a situação dos clientes rádio.");

    static final Report OFFLINE_RADIO = new Report("clientes-radio-offline", "Clientes rádio offline",
        "Clientes rádio offline na última coleta e quantidade de dias desde a primeira leitura DOWN.",
        RADIO, "file", "offline-radio-dialog", "offlineRadioDialog", "ROLE_ADMIN", 40);

    private static final List<Report> REPORTS = List.of(BACKUP_SUMMARY, OUTAGES, OFFLINE_ONUS, OFFLINE_RADIO);

    private ReportCatalog() {}

    record Category(String id, String name, String icon, String description) {}

    record Report(String id, String name, String description, Category category, String icon,
                  String dialogId, String dialogFragment, String authority, int order) {
        boolean permitted(Authentication authentication) {
            return authority == null || (authentication != null && authentication.getAuthorities().stream()
                .anyMatch(granted -> authority.equals(granted.getAuthority())));
        }
    }

    record Group(Category category, List<Report> reports) {}

    static List<Group> available(Authentication authentication) {
        var reports = REPORTS.stream().filter(report -> report.permitted(authentication))
            .sorted(Comparator.comparingInt(Report::order)).toList();
        return reports.stream().map(Report::category).distinct()
            .map(category -> new Group(category, reports.stream()
                .filter(report -> report.category().equals(category)).toList())).toList();
    }
}
