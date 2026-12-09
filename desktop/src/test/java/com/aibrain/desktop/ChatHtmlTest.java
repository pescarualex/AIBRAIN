package com.aibrain.desktop;

import com.aibrain.chat.ChatEngine.Entry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChatHtmlTest {

    @Test
    void agentMarkdownRendersTablesAndCodeButEscapesHtml() {
        String md = "Propun:\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\n```java\nint x = 1 < 2 ? 1 : 0;\n```\n"
            + "<script>alert(1)</script> [link](javascript:alert(1)) <img src=x onerror=alert(1)>";
        String html = ChatHtml.entry(new Entry(5, "claude", "user", 4, true, md, null));
        assertTrue(html.contains("<table>"), html);
        assertTrue(html.contains("<code class=\"language-java\">int x = 1 &lt; 2"), html);
        assertFalse(html.contains("<script>"), html);
        assertFalse(html.contains("<img"), html);
        assertFalse(html.contains("href=\"javascript:"), html);
        assertTrue(html.contains("<span class=\"name\">Claude</span><span class=\"meta\">#5 · răspuns la #4"), html);
    }

    @Test
    void userTextIsPlainAndFailuresAreMarked() {
        String user = ChatHtml.entry(new Entry(3, "user", "claude,codex", null, true, "**nu** <b>bold</b>", null));
        assertTrue(user.contains("<span class=\"to both\">@both</span>"), user);
        assertTrue(user.contains("**nu** &lt;b&gt;bold&lt;/b&gt;"), user);

        String failed = ChatHtml.entry(new Entry(7, "codex", "user", 6, false, "exit 1: <boom>", "sesiune nouă"));
        assertTrue(failed.contains("<span class=\"name\">Codex</span><span class=\"meta\">#7 · EȘUAT la #6 · sesiune nouă"), failed);
        assertTrue(failed.contains("<div class=\"error\">Eroare: exit 1: &lt;boom&gt;</div>"), failed);

        String marker = ChatHtml.entry(new Entry(8, "system", "", null, true, "— sesiune nouă —", null));
        assertTrue(marker.contains("class=\"marker\""), marker);
    }

    @Test
    void javascriptLiteralCannotBreakOut() {
        String lit = ChatHtml.js("a'b\\c\n</script><x> ");
        assertEquals("'a\\'b\\\\c\\n\\x3c/script>\\x3cx>\\u2028'", lit);
    }
}
