package br.com.scriptping.availability;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@DependsOnDatabaseInitialization
public class AvailabilitySettings {
    public record Field(String key, double min, double max, String label, String hint, boolean decimal) {}
    public record Values(Map<String, Double> values) {
        public Values { values = Map.copyOf(values); }
        public double get(String key) { return values.get(key); }
        public int number(String key) { return values.get(key).intValue(); }
        public long seconds(String key) { return number(key) * 1000L; }
        public boolean flag(String key) { return number(key) == 1; }
        public String latency(Double value) {
            return value == null ? "SEM_DADOS" : value > get("critical") ? "CRITICO"
                : value >= get("warning") ? "ATENCAO" : "NORMAL";
        }
        public String availability(Double value) {
            return value == null ? "SEM_DADOS" : value >= get("normalAvailability") ? "NORMAL"
                : value >= get("criticalAvailability") ? "ATENCAO" : "CRITICO";
        }
        public String loss(Double value) {
            return value == null ? "SEM_DADOS" : value >= get("criticalLoss") ? "CRITICO"
                : value > get("normalLoss") ? "ATENCAO" : "NORMAL";
        }
    }
    public record Version(long revision, long start, Values config, String author) {}
    public record State(long revision, Values config, NavigableMap<Long,Version> history) {
        public Version at(long time) { return history.floorEntry(time).getValue(); }
        public Version latest() { return history.lastEntry().getValue(); }
    }
    public record Changed(Values previous, Values next) {}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final ApplicationEventPublisher events;
    private volatile State state;
    private static final Map<String,List<Field>> SECTIONS = new LinkedHashMap<>();
    private static final Map<String,String> LEGACY = new HashMap<>();
    private static final Map<String,Double> SEED = new LinkedHashMap<>();
    static {
        try (var reader = new BufferedReader(new InputStreamReader(
            AvailabilitySettings.class.getResourceAsStream("/availability-migration.txt"), StandardCharsets.UTF_8))) {
            String section = "";
            for (String line : reader.lines().toList()) {
                if (line.startsWith("#")) { section = line.substring(1); continue; }
                var parts = line.split("[|]");
                SEED.put(parts[0], Double.valueOf(parts[1]));
                if (parts.length > 6) LEGACY.put(parts[0], parts[6]);
                SECTIONS.computeIfAbsent(section, k -> new ArrayList<>()).add(new Field(parts[0],
                    Double.parseDouble(parts[2]), Double.parseDouble(parts[3]), parts[4], parts[5],
                    section.equals("Classificação")));
            }
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }
    public static Map<String,List<Field>> sections() { return Collections.unmodifiableMap(SECTIONS); }
    private static final Values INITIAL = new Values(SEED);
    public static Values seed() { return INITIAL; }
    public State state() { return state; }
    public Values current() { return state.config(); }
    public Values active() { return at(System.currentTimeMillis()); }
    public Values at(long time) { return state.at(time).config(); }
    public int number(String key) { return current().number(key); }

    @Autowired
    public AvailabilitySettings(JdbcTemplate jdbc, TransactionTemplate transaction, Environment env,
                                ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.events = events;
        state = transaction.execute(status -> {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM availability_settings", Integer.class) == 0) {
                var initial = new HashMap<>(SEED);
                LEGACY.forEach((key, name) -> {
                    String property = switch (name) {
                        case "PING_INTERVAL_MS" -> "monitor.interval-ms";
                        case "PING_TIMEOUT_MS" -> "monitor.timeout-ms";
                        case "PING_LATENCY_LIMIT_MS" -> "monitor.latency-limit-ms";
                        case "PING_KEEP_RAW" -> "monitor.keep-raw";
                        case "PING_RAW_RETENTION_MINUTES" -> "monitor.raw-retention-minutes";
                        case "PING_CLEANUP_ENABLED" -> "monitor.cleanup-enabled";
                        case "PING_CLEANUP_BATCH_SIZE" -> "monitor.cleanup-batch-size";
                        case "INDICATORS_AGGREGATION_INTERVAL_MS" -> "indicators.aggregation.interval-ms";
                        case "INDICATORS_AGGREGATION_PAGE_SIZE" -> "indicators.aggregation.page-size";
                        default -> name;
                    };
                    String value = env.getProperty(property,env.getProperty(name));
                    if (value == null) return;
                    initial.put(key, switch (value.toLowerCase(Locale.ROOT)) {
                        case "yes","true" -> 1d;
                        case "no","false" -> 0d;
                        default -> Double.valueOf(value);
                    });
                });
                var values = validate(initial);
                jdbc.update("UPDATE ping_sample SET latency_limit=? WHERE latency_limit IS NULL",values.get("critical"));
                jdbc.execute("ALTER TABLE ping_sample ALTER COLUMN latency_limit SET NOT NULL");
                jdbc.update("INSERT INTO availability_settings VALUES(1,1,?)", encode(values));
                record(1, values, "Migração", 0L);
            }
            return read();
        });
    }

    private State read() {
        var history = new TreeMap<Long,Version>();
        jdbc.query("SELECT revision,valid_from,settings,created_by FROM availability_policy_version",
            (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
                var version = new Version(rs.getLong(1),rs.getLong(2),decode(rs.getString(3)),rs.getString(4));
                history.put(version.start(), version);
            });
        if (!history.containsKey(0L)) throw new IllegalStateException("Política inicial ausente");
        return jdbc.queryForObject("SELECT revision,settings FROM availability_settings WHERE id=1",
            (rs,n) -> new State(rs.getLong(1),decode(rs.getString(2)),Collections.unmodifiableNavigableMap(history)));
    }

    private static String encode(Values values) {
        return SEED.keySet().stream().map(k -> k+"="+values.get(k)).collect(java.util.stream.Collectors.joining(","));
    }
    private static Values decode(String text) {
        var values = new HashMap<String,Double>();
        SEED.forEach((key,value) -> { if (key.startsWith("cycle") || key.startsWith("retain") || key.equals("aggregationEnabled") || key.startsWith("cleanup")) values.put(key,value); });
        boolean legacyRetention=true;
        for (String entry : text.split(",")) {
            var pair = entry.split("=");
            if (pair[0].equals("cleanupHours")) {
                values.put("cleanupMinutes", Double.valueOf(pair[1]) * 60);
                continue;
            }
            if (pair[0].equals("retain1")) legacyRetention=false;
            if (pair[0].startsWith("retain") && !SEED.containsKey(pair[0])) continue;
            if (!Set.of("publication","publicationDelay").contains(pair[0])) values.put(pair[0],Double.valueOf(pair[1]));
        }
        // Existing installations may have a replay window longer than the new default.
        if (legacyRetention && values.containsKey("replay"))
            values.merge("retain1",Math.ceil(values.get("replay")/24d),Math::max);
        return validate(values);
    }

    static Values validate(Map<String,Double> input) {
        if (!input.keySet().equals(SEED.keySet())) throw new IllegalArgumentException("Configuração incompleta.");
        var v = new Values(input);
        for (var fields : SECTIONS.values()) for (var f : fields) {
            double n = v.get(f.key());
            if (!Double.isFinite(n) || n < f.min() || n > f.max() || (!f.decimal() && n != Math.rint(n)))
                throw new IllegalArgumentException("Valor inválido para " + f.label());
        }
        if (v.get("warning") >= v.get("critical") || v.get("normalLoss") >= v.get("criticalLoss")
            || v.get("criticalAvailability") >= v.get("normalAvailability"))
            throw new IllegalArgumentException("Confira a ordem dos limites de classificação.");
        if (v.number("stale") > v.number("pingAge")) throw new IllegalArgumentException("Validade maior que a busca de ping.");
        if (v.number("spoolAge") > v.number("replay") || v.number("replay") >= v.number("receipts") * 24)
            throw new IllegalArgumentException("A fila deve caber no reprocessamento e os comprovantes devem durar mais que ele.");
        for (int minutes : br.com.scriptping.aggregation.AggregationResolution.MINUTES) {
            String prefix = "cycle"+minutes;
            if (minutes>1 && v.number(prefix+"Window") % minutes != 0)
                throw new IllegalArgumentException("Use uma janela múltipla de "+minutes+" minutos.");
            if (v.number(prefix+"Query") > v.number(prefix+"Transaction"))
                throw new IllegalArgumentException("O limite da consulta excede o da transação de "+minutes+" min.");
        }
        int previous = 0;
        for (int minutes : br.com.scriptping.aggregation.AggregationResolution.PROMOTION_SOURCES) {
            int days = v.number("retain" + minutes);
            if (days < previous) throw new IllegalArgumentException("A retenção deve aumentar conforme a resolução.");
            previous = days;
        }
        if (v.number("retain1") * 24L < v.number("replay"))
            throw new IllegalArgumentException("A retenção de um minuto deve cobrir o prazo de reprocessamento.");
        if (AvailabilityPeriod.OPTIONS.stream().noneMatch(p -> p.minutes() == v.number("period")))
            throw new IllegalArgumentException("Período inválido.");
        return v;
    }
    private void record(long revision, Values values, String user, Long start) {
        long now = System.currentTimeMillis();
        jdbc.update("INSERT INTO availability_settings_audit VALUES(?,?,?,?)",revision,encode(values),now,user);
        if (start != null) jdbc.update("INSERT INTO availability_policy_version VALUES(?,?,?,?,?)",
            revision,start,encode(values),now,user);
    }
    public synchronized State save(long revision, Map<String,Double> input, String user) {
        var next = validate(input);
        var before = state;
        if (before.revision() != revision) throw new IllegalArgumentException("Configuração alterada. Recarregue a página.");
        if (next.equals(before.config())) return before;
        boolean policy = SECTIONS.get("Classificação").stream().anyMatch(f -> next.get(f.key()) != before.config().get(f.key()))
            || next.number("interval") != before.config().number("interval");
        state = transaction.execute(status -> {
            if (jdbc.update("UPDATE availability_settings SET revision=?,settings=? WHERE id=1 AND revision=?",
                revision+1,encode(next),revision) != 1) throw new IllegalArgumentException("Recarregue a configuração antes de salvar.");
            long start = (System.currentTimeMillis()/60000+1)*60000;
            if (policy && start <= before.latest().start())
                throw new IllegalArgumentException("Aguarde a ativação da regra já programada para o próximo minuto.");
            record(revision+1,next,user,policy ? start : null);
            return read();
        });
        events.publishEvent(new Changed(before.config(),next));
        return state;
    }
}
