package dev.graphharness.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LlmSettingsTest {
    @Test
    void signsOutWithoutDiscardingTheAccountRegistrationOrRoleAssignment() {
        var store = new LlmStore("", "");
        var oauth = mock(ChatGptOAuth.class);
        var settings = new LlmSettings(store, oauth);
        store.update(state -> new LlmStore.State(state.hostId(),
            new ChatGptOAuth.Session("oaiapp_test", "test-user", "old-access", "old-refresh",
                "old-identity", Instant.now().plusSeconds(3600), false), state.keys(), state.roles()));
        var role = settings.saveRole(UUID.randomUUID(), "Reviewer", "chatgpt-plus", "gpt-test");

        settings.removeConnection("chatgpt-plus");

        assertThat(store.snapshot().chatGpt()).isNotNull();
        assertThat(store.snapshot().chatGpt().clientId()).isEqualTo("oaiapp_test");
        assertThat(store.snapshot().chatGpt().subject()).isEqualTo("test-user");
        assertThat(store.snapshot().chatGpt().accessToken()).isNull();
        assertThat(store.snapshot().chatGpt().refreshToken()).isNull();
        assertThat(settings.role(role.id())).isEqualTo(role);
        assertThat(settings.snapshot().connections().getFirst().connected()).isFalse();

        settings.forgetChatGpt();

        assertThat(store.snapshot().chatGpt()).isNull();
        assertThat(settings.role(role.id()).name()).isEqualTo("Reviewer");
        assertThat(settings.role(role.id()).connectionId()).isNull();
    }
}
