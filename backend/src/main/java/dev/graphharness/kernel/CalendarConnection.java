package dev.graphharness.kernel;

import java.security.GeneralSecurityException;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
final class CalendarConnection {
    private static final JsonMapper JSON = new JsonMapper();
    private final KernelStore store;
    private final CalendarCredentialCipher cipher;
    private final OwnerCalendar external;
    private final GoogleCalendarHttp google;
    private OwnerCalendar active;

    CalendarConnection(KernelStore store, CalendarCredentialCipher cipher, OwnerCalendar external, GoogleCalendarHttp google) {
        this.store = store;
        this.cipher = cipher;
        this.external = external;
        this.google = google;
    }

    synchronized Status status() {
        if (google.externallyManaged()) {
            return new Status(external.hasTarget() && google.hasExternalCredentials(), true);
        }
        return new Status(current() != external, false);
    }

    synchronized Status connect(Credentials credentials) {
        if (google.externallyManaged()) {
            throw KernelProblem.conflict("calendar_managed_externally", "Подключением Google Calendar управляет служба.");
        }
        credentials.validate();
        var binding = new Binding(UUID.randomUUID().toString(), credentials);
        byte[] sealed;
        try {
            sealed = cipher.sealCalendarCredentials(JSON.writeValueAsString(binding));
        } catch (GeneralSecurityException | JacksonException error) {
            throw storageFailure();
        }
        var calendar = open(binding);
        store.database().write(connection -> {
            KernelDatabase.execute(connection, """
                INSERT INTO owner_calendar_connection(singleton, sealed_credentials) VALUES (1, ?)
                ON CONFLICT(singleton) DO UPDATE SET sealed_credentials=excluded.sealed_credentials
                """, sealed);
            return null;
        });
        active = calendar;
        return new Status(true, false);
    }

    synchronized OwnerCalendar current() {
        if (google.externallyManaged()) return external;
        if (active == null) {
            byte[] sealed = store.database().read(connection -> KernelDatabase.one(connection,
                "SELECT sealed_credentials FROM owner_calendar_connection WHERE singleton=1", row -> row.getBytes(1)));
            if (sealed == null) return external;
            try {
                var binding = JSON.readValue(cipher.openCalendarCredentials(sealed), Binding.class);
                active = open(binding);
            } catch (GeneralSecurityException | JacksonException error) {
                throw storageFailure();
            }
        }
        return active;
    }

    // Keep changing the account and writing its confirmed event mutually exclusive.
    synchronized OwnerCalendar.CalendarEvent create(OwnerCalendar.EventInput input, String expectedTarget, Runnable beforeWrite) {
        var calendar = current();
        if (expectedTarget != null && !expectedTarget.equals(calendar.configuredTarget())) {
            throw KernelProblem.conflict("calendar_proposal_stale",
                "Календарь изменился. Попросите создать новый черновик.");
        }
        return calendar.create(input, beforeWrite);
    }

    private OwnerCalendar open(Binding binding) {
        return new OwnerCalendar("primary", binding.id(), google.session(binding.credentials()));
    }

    private static KernelProblem storageFailure() {
        return KernelProblem.unavailable("Защищённое хранилище Google Calendar недоступно.", null);
    }

    record Status(boolean connected, boolean managedExternally) {}

    record Credentials(String clientId, String clientSecret, String refreshToken) {
        void validate() {
            if (!valid(clientId) || !valid(clientSecret) || !valid(refreshToken)) {
                throw KernelProblem.invalid("Требуются данные авторизации Google Calendar.");
            }
        }
        private static boolean valid(String value) {
            return value != null && !value.isBlank() && value.length() <= 8192 && value.chars().noneMatch(Character::isISOControl);
        }
        @Override public String toString() { return "Google Calendar credentials"; }
    }
    private record Binding(String id, Credentials credentials) {}
}
