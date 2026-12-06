package dev.graphharness.kernel;

import java.security.GeneralSecurityException;

/** Seals the bot credential using the persistent OS-backed profile key. */
public interface TelegramTokenCipher {
    byte[] sealTelegramToken(String token) throws GeneralSecurityException;
    String openTelegramToken(byte[] sealed) throws GeneralSecurityException;
}
