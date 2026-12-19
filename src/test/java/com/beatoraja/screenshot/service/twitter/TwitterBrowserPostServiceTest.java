package com.beatoraja.screenshot.service.twitter;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TwitterBrowserPostServiceTest {

    @Test
    void firstMatchExpressionTriesSelectorsInGivenOrder() {
        String js = TwitterBrowserPostService.firstMatchExpression(List.of("a.first", "b.second"));

        assertTrue(js.contains("var s=['a.first','b.second']"), js);
        assertTrue(js.contains("for(var i=0;i<s.length;i++)"), js);
    }

    @Test
    void firstMatchExpressionEscapesQuotesAndBackslashes() {
        String js = TwitterBrowserPostService.firstMatchExpression(List.of("[a='x\\y']"));

        assertTrue(js.contains("'[a=\\'x\\\\y\\']'"), js);
    }

    @Test
    void longStandingSelectorsAreTriedFirst() {
        assertTrue(TwitterBrowserPostService.TEXTBOX_SELECTORS.get(0)
                .startsWith("div[data-testid^=\"tweetTextarea_\"]"));
        assertEquals("[data-testid=\"tweetButton\"]", TwitterBrowserPostService.POST_BUTTON_SELECTORS.get(0));
        assertEquals("input[data-testid=\"fileInput\"]", TwitterBrowserPostService.FILE_INPUT_SELECTORS.get(0));
    }

    @Test
    void textboxFallbacksIncludeTextareaAndGenericEditable() {
        List<String> selectors = TwitterBrowserPostService.TEXTBOX_SELECTORS;

        assertTrue(selectors.contains("textarea[data-testid^=\"tweetTextarea_\"]"));
        assertTrue(selectors.contains("[role=\"dialog\"] [contenteditable=\"true\"][role=\"textbox\"]"));
    }
}
