package com.beatoraja.screenshot.service.twitter;

import com.beatoraja.screenshot.util.AppLogging;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

public class ChromiumDevToolsClient {

    private static final Logger LOG = AppLogging.get(ChromiumDevToolsClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> COOKIE_URLS = List.of("https://x.com", "https://twitter.com");
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration PAGE_LOAD_TIMEOUT = Duration.ofSeconds(10);
    private static final long PAGE_LOAD_POLL_MILLIS = 250;
    /** Shared by the readiness probes, which run every 150 ms while a browser starts. */
    private static final HttpClient PROBE_CLIENT = HttpClient.newHttpClient();

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final int debugPort;

    public ChromiumDevToolsClient(int debugPort) {
        this.debugPort = debugPort;
    }

    public static int waitForDebugPort(Path userDataDir, Duration timeout) throws IOException, InterruptedException {
        Path portFile = userDataDir.resolve("DevToolsActivePort");
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        IOException lastError = null;

        while (System.currentTimeMillis() < deadline) {
            if (Files.exists(portFile)) {
                try {
                    List<String> lines = Files.readAllLines(portFile, StandardCharsets.UTF_8);
                    if (!lines.isEmpty() && !lines.get(0).isBlank()) {
                        int port = Integer.parseInt(lines.get(0).trim());
                        if (isDebugPortReady(port)) {
                            return port;
                        }
                        lastError = new IOException("デバッグポート " + port + " に接続できません");
                    }
                } catch (NumberFormatException e) {
                    lastError = new IOException("DevToolsActivePort の内容が不正です");
                }
            }
            Thread.sleep(150);
        }
        if (lastError != null) {
            throw new IOException("ブラウザのデバッグポート取得がタイムアウトしました: " + lastError.getMessage());
        }
        throw new IOException("ブラウザのデバッグポート取得がタイムアウトしました（DevToolsActivePort が作成されません）");
    }

    private static boolean isDebugPortReady(int port) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/json/version"))
                    .timeout(Duration.ofSeconds(3))
                    .GET()
                    .build();
            HttpResponse<String> response = PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() < 400 && response.body().contains("webSocketDebuggerUrl");
        } catch (Exception e) {
            return false;
        }
    }

    public TwitterCookies readTwitterCookies() throws Exception {
        String webSocketUrl = findOrCreatePage("https://x.com/home");
        try (ChromiumCdpSession session = ChromiumCdpSession.connect(httpClient, webSocketUrl, HTTP_TIMEOUT)) {
            session.send("Network.enable", Map.of(), COMMAND_TIMEOUT);
            session.send("Page.navigate", Map.of("url", "https://x.com/home"), COMMAND_TIMEOUT);
            waitForPageLoad(session);
            JsonNode result = session.send("Network.getCookies", Map.of("urls", COOKIE_URLS), COMMAND_TIMEOUT);
            return parseCookies(result);
        }
    }

    /**
     * Waits until the page reports it has finished loading (so cookies x.com refreshes on load
     * are in place), up to {@link #PAGE_LOAD_TIMEOUT}. Not finishing in time is not an error:
     * the cookies are read anyway and the caller retries if they are incomplete.
     */
    private static void waitForPageLoad(ChromiumCdpSession session) throws Exception {
        long deadline = System.currentTimeMillis() + PAGE_LOAD_TIMEOUT.toMillis();
        while (System.currentTimeMillis() < deadline) {
            JsonNode state = session.send("Runtime.evaluate",
                    Map.of("expression", "document.readyState", "returnByValue", true), COMMAND_TIMEOUT);
            if ("complete".equals(state.path("result").path("value").asText())) {
                return;
            }
            Thread.sleep(PAGE_LOAD_POLL_MILLIS);
        }
    }

    /**
     * Opens (or reuses) a tab in this debugged browser and returns a connected CDP session,
     * for callers that need to drive the page directly (e.g. UI automation).
     */
    public ChromiumCdpSession openSession(String initialUrl) throws Exception {
        String webSocketUrl = findOrCreatePage(initialUrl);
        return ChromiumCdpSession.connect(httpClient, webSocketUrl, HTTP_TIMEOUT);
    }

    private TwitterCookies parseCookies(JsonNode result) throws IOException {
        Map<String, String> values = new HashMap<>();
        for (JsonNode cookie : result.path("cookies")) {
            if (!isTwitterDomain(cookie.path("domain").asText(""))) {
                continue;
            }
            values.putIfAbsent(cookie.path("name").asText(), cookie.path("value").asText());
        }
        String authToken = values.get("auth_token");
        String ct0 = values.get("ct0");
        if ((authToken == null || authToken.isBlank()) && (ct0 == null || ct0.isBlank())) {
            throw new IOException("auth_token / ct0 が見つかりませんでした（ログイン状態が保存されていない可能性があります）");
        }
        return new TwitterCookies(values);
    }

    private static boolean isTwitterDomain(String domain) {
        if (domain == null || domain.isBlank()) {
            return false;
        }
        String normalized = domain.startsWith(".") ? domain.substring(1) : domain;
        return normalized.equals("x.com")
                || normalized.equals("twitter.com")
                || normalized.endsWith(".x.com")
                || normalized.endsWith(".twitter.com");
    }

    /**
     * Picks the tab to drive from a {@code /json/list} answer: a page already showing
     * {@code url} if there is one, otherwise the first page. Preferring the URL matters
     * when the profile opens more than one tab (a restored or start-up page), where the
     * first page may not be the one that was just opened. Logs the pages seen when there
     * is more than one, so a wrong pick can be traced.
     *
     * @return the chosen page's WebSocket URL, or {@code null} if there is no page
     */
    static String choosePageTarget(JsonNode targets, String url) {
        List<JsonNode> pages = new ArrayList<>();
        for (JsonNode target : targets) {
            String webSocketUrl = target.path("webSocketDebuggerUrl").asText("");
            if ("page".equals(target.path("type").asText("")) && !webSocketUrl.isBlank()) {
                pages.add(target);
            }
        }
        if (pages.isEmpty()) {
            return null;
        }
        if (pages.size() > 1) {
            List<String> urls = new ArrayList<>();
            for (JsonNode page : pages) {
                urls.add(page.path("url").asText(""));
            }
            LOG.info("Browser has " + pages.size() + " tabs; looking for " + url + " among " + urls);
        }
        for (JsonNode page : pages) {
            if (url != null && url.equals(page.path("url").asText(""))) {
                return page.path("webSocketDebuggerUrl").asText();
            }
        }
        return pages.get(0).path("webSocketDebuggerUrl").asText();
    }

    private String findOrCreatePage(String url) throws IOException, InterruptedException {
        HttpRequest listRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + debugPort + "/json/list"))
                .timeout(HTTP_TIMEOUT)
                .GET()
                .build();
        HttpResponse<String> listResponse = httpClient.send(listRequest, HttpResponse.BodyHandlers.ofString());
        if (listResponse.statusCode() < 400) {
            String chosen = choosePageTarget(MAPPER.readTree(listResponse.body()), url);
            if (chosen != null) {
                return chosen;
            }
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + debugPort + "/json/new?" + url))
                .timeout(HTTP_TIMEOUT)
                .PUT(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
            throw new IOException("CDP タブ作成に失敗しました (HTTP " + response.statusCode() + ")");
        }
        JsonNode node = MAPPER.readTree(response.body());
        String webSocketUrl = node.path("webSocketDebuggerUrl").asText(null);
        if (webSocketUrl == null || webSocketUrl.isBlank()) {
            throw new IOException("CDP WebSocket URL を取得できませんでした");
        }
        return webSocketUrl;
    }
}
