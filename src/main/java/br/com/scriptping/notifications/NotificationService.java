package br.com.scriptping.notifications;

import br.com.scriptping.zabbix.ZabbixClient;
import br.com.scriptping.zabbix.ZabbixSettings;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.*;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class NotificationService {
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private final ZabbixClient client;
    private final ZabbixSettings settings;

    public NotificationService(JdbcTemplate db, TransactionTemplate transaction, ZabbixClient client,
                               ZabbixSettings settings) {
        this.db = db;
        this.transaction = transaction;
        this.client = client;
        this.settings = settings;
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> SOUNDS = Set.of("cristal", "elo", "gota", "pulso", "radar",
        "digital", "soft", "urgent", "signal", "bell", "silent");

    public record Sound(String sound, Integer volume) {
        boolean valid() {
            return sound != null && SOUNDS.contains(sound) && volume != null && volume >= 0 && volume <= 100;
        }
    }

    public record Preferences(boolean enabled, Set<Integer> levels, String sound, Integer volume,
                              String soundMode, Map<Integer, Sound> severitySounds) {
        public Preferences {
            if (soundMode == null) soundMode = "DEFAULT";
            if (severitySounds == null) severitySounds = Map.of();
        }

        public Preferences(boolean enabled, Set<Integer> levels, String sound, int volume) {
            this(enabled, levels, sound, volume, "DEFAULT", Map.of());
        }

        boolean valid() {
            return levels != null && levels.stream().allMatch(Preferences::isLevel)
                && new Sound(sound, volume).valid()
                && severitySounds.entrySet().stream().allMatch(e -> isLevel(e.getKey())
                    && e.getValue() != null && e.getValue().valid())
                && (soundMode.equals("DEFAULT") || (soundMode.equals("PER_SEVERITY")
                    && severitySounds.keySet().containsAll(levels)));
        }

        private static boolean isLevel(Integer level) {
            return level != null && level >= 0 && level <= 5;
        }
    }

    private static Map<Integer, Sound> decodeSounds(String json) {
        try {
            return JSON.readValue(json, new TypeReference<Map<Integer, Sound>>() {});
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Preferências de som inválidas", ex);
        }
    }

    private static final Preferences DEFAULTS = new Preferences(true, Set.of(4, 5), "cristal", 70);

    private static int levelMask(Set<Integer> levels) {
        return levels.stream().mapToInt(n -> 1 << n).sum();
    }

    public Preferences preferences(long user) {
        return db.query("SELECT * FROM notification_settings WHERE user_id=?", (rs, i) -> {
            int mask = rs.getInt("levels");
            var levels = new HashSet<Integer>();
            IntStream.range(0, 6).filter(n -> (mask & (1 << n)) != 0).forEach(levels::add);
            return new Preferences(rs.getBoolean("enabled"), levels, rs.getString("sound"), rs.getInt("volume"),
                rs.getString("sound_mode"), decodeSounds(rs.getString("severity_sounds")));
        }, user).stream().findFirst().orElse(DEFAULTS);
    }

    @Transactional
    public void save(long user, Preferences p) {
        var sounds = new HashMap<>(preferences(user).severitySounds());
        sounds.putAll(p.severitySounds());
        String json;
        try {
            json = JSON.writeValueAsString(sounds);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Não foi possível salvar os sons", ex);
        }
        int mask = levelMask(p.levels);
        long now = System.currentTimeMillis();
        if (db.update("""
            UPDATE notification_settings SET enabled_since=CASE WHEN enabled AND levels=? THEN enabled_since ELSE ? END,
                enabled=TRUE, levels=?, sound=?, volume=?, sound_mode=?, severity_sounds=? WHERE user_id=?
            """, mask, now, mask, p.sound, p.volume, p.soundMode, json, user) == 0) {
            db.update("""
                INSERT INTO notification_settings(user_id,enabled,levels,sound,volume,enabled_since,sound_mode,severity_sounds)
                VALUES(?,TRUE,?,?,?,?,?,?)
                """, user, mask, p.sound, p.volume, now, p.soundMode, json);
        }
    }

    private record Subscriber(long user, int mask, long since) {}
    private List<Subscriber> subscribers() {
        return db.query("""
            SELECT u.id, COALESCE(s.levels, ?), COALESCE(s.enabled_since, u.created_at)
            FROM app_user u LEFT JOIN notification_settings s ON s.user_id = u.id
            WHERE s.user_id IS NULL OR s.levels <> 0
            """, (rs, i) -> new Subscriber(rs.getLong(1), rs.getInt(2), rs.getLong(3)), levelMask(DEFAULTS.levels));
    }

    @Scheduled(fixedDelay = 15000, initialDelay = 15000, scheduler = "notificationScheduler")
    public void collect() {
        var source = settings.current();
        if (source.inventory().isEmpty() || source.url().isBlank()) return;
        var since = subscribers().stream().mapToLong(Subscriber::since).min();
        if (since.isEmpty()) return;
        String url = source.url();
        String cursor = "SELECT last_event FROM notification_progress WHERE source_url=?";
        if (db.queryForList(cursor, Long.class, url).isEmpty()) {
            db.update("INSERT INTO notification_progress(source_url,last_event) VALUES(?,0)", url);
        }
        long after = db.queryForObject(cursor, Long.class, url);
        // Keep the network request outside the database transaction.
        var events = client.openings(url, source.inventory(), after, since.getAsLong());
        if (events.isEmpty() || source != settings.current()) return;
        transaction.executeWithoutResult(status -> {
            if (db.update("UPDATE notification_progress SET last_event=? WHERE source_url=? AND last_event=?",
                    events.getLast().id(), url, after) == 0) return;
            var users = subscribers();
            for (var event : events) {
                var recipients = users.stream().filter(u -> (u.mask & (1 << event.severity())) != 0
                    && event.timestamp() >= u.since / 1000 * 1000).toList();
                if (recipients.isEmpty()) continue;
                db.update("""
                    INSERT INTO notification_event(source_url,event_id,title,hosts,severity,opened_at,received_at)
                    VALUES(?,?,?,?,?,?,?)
                    """, url, event.id(), event.title(), event.hosts(), event.severity(), event.timestamp(), System.currentTimeMillis());
                long id = db.queryForObject("SELECT id FROM notification_event WHERE source_url=? AND event_id=?",
                    Long.class, url, event.id());
                db.batchUpdate("INSERT INTO user_notification(user_id,notification_id) VALUES(?,?)",
                    recipients, 100, (ps, u) -> {
                        ps.setLong(1, u.user);
                        ps.setLong(2, id);
                    });
            }
        });
    }

    @Scheduled(fixedDelay = 3600000, initialDelay = 60000, scheduler = "notificationScheduler")
    @Transactional
    public void cleanup() {
        db.update("""
            DELETE FROM user_notification WHERE (user_id, notification_id) IN
            (SELECT user_id,notification_id FROM user_notification WHERE read_at < ? LIMIT 2000)
            """, System.currentTimeMillis() - Duration.ofDays(90).toMillis());
        db.update("""
            DELETE FROM notification_event WHERE id IN (SELECT e.id FROM notification_event e
            WHERE NOT EXISTS (SELECT 1 FROM user_notification n WHERE n.notification_id=e.id) LIMIT 2000)
            """);
    }

    public record Item(long id, String eventId, String title, String hosts, int severity, long openedAt, Long receivedAt, boolean read) {}
    public record Inbox(long user, long unread, long latest, Preferences preferences, List<Item> items) {}

    public Inbox inbox(long user, boolean all, long before, long after, boolean summary) {
        long unread = unreadCount(user);
        long latest = db.queryForObject("SELECT COALESCE(MAX(notification_id),0) FROM user_notification WHERE user_id=?",
            Long.class, user);
        var items = summary && (after < 0 || after >= latest) ? List.<Item>of() : db.query("""
            SELECT e.*,n.read_at FROM user_notification n JOIN notification_event e ON e.id=n.notification_id
            WHERE n.user_id=? AND n.notification_id<? AND n.notification_id>? AND n.notification_id<=?
            """ + (all ? "" : " AND n.read_at IS NULL") + " ORDER BY n.notification_id DESC LIMIT 20",
            (rs, i) -> new Item(rs.getLong("id"),
                Objects.equals(settings.current().url(), rs.getString("source_url")) ? rs.getString("event_id") : null,
                rs.getString("title"), rs.getString("hosts"), rs.getInt("severity"), rs.getLong("opened_at"),
                rs.getObject("received_at", Long.class), rs.getObject("read_at") != null), user, before, after, latest);
        return new Inbox(user, unread, latest, preferences(user), items);
    }

    public long unreadCount(long user) {
        return db.queryForObject("SELECT COUNT(*) FROM user_notification WHERE user_id=? AND read_at IS NULL",
            Long.class, user);
    }

    public void read(long user, long id, boolean all) {
        db.update("UPDATE user_notification SET read_at=? WHERE user_id=? AND read_at IS NULL AND notification_id"
            + (all ? "<=?" : "=?"), System.currentTimeMillis(), user, id);
    }
}
