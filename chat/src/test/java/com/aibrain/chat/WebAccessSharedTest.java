package com.aibrain.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two processes on the same files (the phone service and the desktop app), as two instances here: a
 * pairing code made by one is taken by the other, once; a device paired by one is known to the other; a
 * revocation by one locks the device out of the other at once.
 */
class WebAccessSharedTest {

    @TempDir
    Path dir;

    private WebAccess fresh() throws Exception {
        Constructor<WebAccess> c = WebAccess.class.getDeclaredConstructor(Path.class);
        c.setAccessible(true);
        return c.newInstance(dir);
    }

    @Test
    void aPairingCodeFromTheAppWorksOnceInTheService() throws Exception {
        WebAccess app = fresh(), service = fresh();
        String code = app.newPairingCode();
        assertFalse(Files.readString(dir.resolve("web-pairing.json")).contains(code), "doar hash-ul e pe disc");
        assertFalse(service.takePairingCode("altceva"));
        assertTrue(service.takePairingCode(code));
        assertFalse(service.takePairingCode(code), "o singură dată");
        assertFalse(app.takePairingCode(code));
    }

    @Test
    void aRevocationInTheAppLocksTheDeviceOutOfTheService() throws Exception {
        WebAccess app = fresh(), service = fresh();
        WebAccess.Paired p = service.pair("telefon", "eu@example.com");
        assertNotNull(service.device(p.token()));
        assertEquals(1, app.devices().size(), "aplicația vede dispozitivul asociat de serviciu");
        assertTrue(app.revoke(p.device().id));
        assertNull(service.device(p.token()), "revocat: cookie-ul nu mai merge");
        // A later change by the service does not bring it back.
        WebAccess.Paired q = service.pair("tabletă", "");
        assertEquals(1, app.devices().size());
        assertEquals("tabletă", app.devices().get(0).name);
        assertNotNull(app.device(q.token()));
    }

    @Test
    void forgettingAllDevicesAlsoDropsTheCodesInPlay() throws Exception {
        WebAccess app = fresh(), service = fresh();
        String code = app.newPairingCode();
        service.pair("telefon", "");
        assertEquals(1, app.revokeAll());
        assertFalse(service.takePairingCode(code));
        assertTrue(service.devices().isEmpty());
    }
}
