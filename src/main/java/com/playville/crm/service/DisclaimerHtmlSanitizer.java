package com.playville.crm.service;

import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.PolicyFactory;
import org.owasp.html.Sanitizers;

/**
 * Disclaimer templates are admin-authored HTML that is shown to customers on the public signing page
 * and on staff tablets. Only document formatting is kept; scripts, event handlers, iframes, forms,
 * images and javascript: links are removed so a template can never run code in a viewer's browser.
 */
public final class DisclaimerHtmlSanitizer {

    private static final PolicyFactory POLICY = Sanitizers.FORMATTING
            .and(Sanitizers.BLOCKS)   // p, div, headings, blockquote, ul/ol/li
            .and(Sanitizers.TABLES)
            .and(Sanitizers.LINKS)
            .and(new HtmlPolicyBuilder()
                    .allowElements("hr", "br", "section", "article", "header", "footer", "small", "mark")
                    .toFactory());

    private DisclaimerHtmlSanitizer() {}

    public static String sanitize(String html) {
        return html == null ? null : POLICY.sanitize(html);
    }
}
