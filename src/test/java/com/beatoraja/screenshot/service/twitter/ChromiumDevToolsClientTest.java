package com.beatoraja.screenshot.service.twitter;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ChromiumDevToolsClientTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode targets(String json) throws Exception {
        return MAPPER.readTree(json);
    }

    @Test
    void prefersThePageShowingTheRequestedUrl() throws Exception {
        JsonNode list = targets("""
                [{"type":"page","url":"https://x.com/home","webSocketDebuggerUrl":"ws://restored"},
                 {"type":"page","url":"about:blank","webSocketDebuggerUrl":"ws://blank"}]
                """);

        assertEquals("ws://blank", ChromiumDevToolsClient.choosePageTarget(list, "about:blank"));
    }

    @Test
    void fallsBackToTheFirstPageWhenNoneShowsTheUrl() throws Exception {
        JsonNode list = targets("""
                [{"type":"service_worker","url":"https://x.com/sw.js","webSocketDebuggerUrl":"ws://sw"},
                 {"type":"page","url":"https://x.com/home","webSocketDebuggerUrl":"ws://first"},
                 {"type":"page","url":"chrome://newtab/","webSocketDebuggerUrl":"ws://second"}]
                """);

        assertEquals("ws://first", ChromiumDevToolsClient.choosePageTarget(list, "about:blank"));
    }

    @Test
    void returnsNullWhenThereIsNoUsablePage() throws Exception {
        JsonNode list = targets("""
                [{"type":"page","url":"about:blank","webSocketDebuggerUrl":""},
                 {"type":"background_page","url":"chrome-extension://x","webSocketDebuggerUrl":"ws://bg"}]
                """);

        assertNull(ChromiumDevToolsClient.choosePageTarget(list, "about:blank"));
    }
}
