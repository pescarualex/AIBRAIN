package com.aibrain.chat;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The systemd unit of the phone service: what it runs, with which environment, and its restarts. */
class PhoneServiceTest {

    @Test
    void theUnitRunsTheLauncherWithThePathAndTheAibrainSettingsOnly() {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", "/home/u/.nvm/versions/node/v24/bin:/usr/bin");
        env.put("AIBRAIN_WEB_PORT", "8765");
        env.put("SECRET_TOKEN", "nu");
        String u = PhoneService.unit(List.of("/opt/aibrain/bin/AIBRAIN", "--phone-service"), env);
        assertTrue(u.contains("\nExecStart=/opt/aibrain/bin/AIBRAIN --phone-service\n"), u);
        assertTrue(u.contains("\nEnvironment=PATH=/home/u/.nvm/versions/node/v24/bin:/usr/bin\n"), u);
        assertTrue(u.contains("\nEnvironment=AIBRAIN_WEB_PORT=8765\n"), u);
        assertFalse(u.contains("SECRET_TOKEN"), u);
        assertTrue(u.contains("\nRestart=on-failure\n"), u);
        assertTrue(u.contains("\nWantedBy=default.target\n"), u);
    }

    @Test
    void wordsWithSpacesQuotesOrPercentAreQuotedForSystemd() {
        assertEquals("/opt/aibrain/bin/AIBRAIN", PhoneService.quote("/opt/aibrain/bin/AIBRAIN"));
        assertEquals("\"/home/u/My Apps/AIBRAIN\"", PhoneService.quote("/home/u/My Apps/AIBRAIN"));
        assertEquals("\"a\\\"b\"", PhoneService.quote("a\"b"));
        assertEquals("\"100%%\"", PhoneService.quote("100%"));
    }
}
