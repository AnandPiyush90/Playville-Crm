package com.playville.crm.service;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class DisclaimerHtmlSanitizerTest {

    @Test
    void removesScriptsEventHandlersAndJavascriptLinks() {
        String dirty = "<p onclick=\"steal()\">Rules</p><script>fetch('//evil')</script>"
                + "<img src=x onerror=alert(1)><iframe src=\"//evil\"></iframe>"
                + "<a href=\"javascript:alert(1)\">x</a><a href=\"https://playville.in\">site</a>";

        String clean = DisclaimerHtmlSanitizer.sanitize(dirty);

        assertThat(clean).doesNotContain("script", "onclick", "onerror", "<img", "<iframe", "javascript:");
        assertThat(clean).contains("<p>Rules</p>", "href=\"https://playville.in\"");
    }

    @Test
    void keepsTheBundledPlayvilleDisclaimerText() throws Exception {
        String html;
        try (InputStream in = getClass().getResourceAsStream("/disclaimer/conditions-of-entry.html")) {
            html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        String clean = DisclaimerHtmlSanitizer.sanitize(html);

        assertThat(clean).contains("<ol>", "<li>", "<p>");
        assertThat(count(clean, "<li>")).isEqualTo(count(html, "<li>"));
    }

    private static int count(String haystack, String needle) {
        return haystack.split(java.util.regex.Pattern.quote(needle), -1).length - 1;
    }
}
