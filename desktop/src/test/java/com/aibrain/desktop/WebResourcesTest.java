package com.aibrain.desktop;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/** The "Telefon" toggle serves the web chat from this app's classpath: its files must be packaged. */
class WebResourcesTest {
    @Test void webChatFilesArePackaged() {
        for (String f : new String[]{"index.html", "app.js", "manifest.webmanifest", "icon.svg", "icon-192.png", "icon-512.png", "thread.js", "sw.js"})
            assertNotNull(WebResourcesTest.class.getResource("/web/" + f), "lipsește web/" + f);
    }
}
