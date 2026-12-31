package br.com.scriptping.notifications;

import br.com.scriptping.notifications.NotificationService.Preferences;
import br.com.scriptping.notifications.NotificationService.Sound;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class NotificationPreferencesTests {
    @Test void allowsEmptySelectionAndIndependentVolumes() {
        assertThat(new Preferences(true, Set.of(), "elo", 0).valid()).isTrue();
        var sounds = Map.of(3, new Sound("gota", 0), 5, new Sound("gota", 100));
        assertThat(new Preferences(true, Set.of(3, 5), "elo", 40, "PER_SEVERITY", sounds).valid()).isTrue();
        assertThat(new Preferences(false, Set.of(3), "elo", 40, "DEFAULT", sounds).valid()).isTrue();
    }

    @Test void rejectsMissingOrInvalidAudioAndLevels() {
        for (var sound : new Sound[]{new Sound("other", 80), new Sound("elo", -1),
                new Sound("elo", 101), new Sound("elo", null)}) {
            assertThat(new Preferences(true, Set.of(4), "elo", 60, "PER_SEVERITY", Map.of(4, sound)).valid()).isFalse();
        }
        assertThat(new Preferences(true, Set.of(6), "elo", 80).valid()).isFalse();
        assertThat(new Preferences(true, Set.of(1), "elo", 80, "OTHER", Map.of()).valid()).isFalse();
        assertThat(new Preferences(true, Set.of(1), "elo", 80, "PER_SEVERITY", Map.of()).valid()).isFalse();
        assertThat(new Preferences(true, Set.of(1), "unknown", 80).valid()).isFalse();
    }
}
