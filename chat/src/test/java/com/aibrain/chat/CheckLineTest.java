package com.aibrain.chat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class CheckLineTest {
    @Test
    void theVerdictIsSetApartSoItReadsAtAGlance() {
        assertEquals("Verificare după #420: <b class=\"verdict\">✅ trece</b> · python3 -m unittest · 15 s",
            ThreadHtml.verdict("Verificare după #420: ✅ trece · python3 -m unittest · 15 s"));
        assertEquals("Verificare după #7: <b class=\"verdict\">❌ pică (cod 1)</b> · npm test &amp;&amp; x",
            ThreadHtml.verdict("Verificare după #7: ❌ pică (cod 1) · npm test && x"));
        assertEquals("Comanda make: <b class=\"verdict\">❌ nu a pornit: &lt;lipsă&gt;</b>",
            ThreadHtml.verdict("Comanda make: ❌ nu a pornit: <lipsă>"));
        assertEquals("Verificare &lt;fără verdict&gt;", ThreadHtml.verdict("Verificare <fără verdict>"));
    }
}
