package dev.graphharness.kernel;

import java.security.GeneralSecurityException;

public interface CalendarCredentialCipher {
    byte[] sealCalendarCredentials(String credentials) throws GeneralSecurityException;
    String openCalendarCredentials(byte[] sealed) throws GeneralSecurityException;
}
