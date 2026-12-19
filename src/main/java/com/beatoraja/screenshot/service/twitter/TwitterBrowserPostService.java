package com.beatoraja.screenshot.service.twitter;

import com.beatoraja.screenshot.service.ClixService;
import com.beatoraja.screenshot.util.AppLogging;
import com.beatoraja.screenshot.util.AppPaths;
import com.beatoraja.screenshot.util.ProcessUtils;
import java.util.logging.Level;
import java.util.logging.Logger;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Prepares a tweet by opening a normal, visible Chrome/Edge window on the
 * persisted login profile and auto-filling the x.com compose UI (text +
 * images) through CDP. The actual "Post" click is left to the user, so the
 * request that reaches X is a genuine, human-initiated action rather than a
 * fully scripted one.
 *
 * This is the primary posting path for {@link ClixService}. A fully automated
 * version (auto-clicking Post too) was tried first and got blocked by X's
 * automation detection (error 226), which is why the final action is left to
 * a human.
 */
public class TwitterBrowserPostService {

    private static final Logger LOG = AppLogging.get(TwitterBrowserPostService.class);
    private static final String COMPOSE_URL = "https://x.com/compose/post";
    /*
     * X rolls out compose-UI changes to some accounts before others, so the element
     * lookups below try the long-standing data-testid first and then progressively
     * more generic fallbacks. The order matters: the first selector that matches wins.
     */
    static final List<String> TEXTBOX_SELECTORS = List.of(
            "div[data-testid^=\"tweetTextarea_\"]:not([data-testid$=\"_label\"])",
            "[data-testid^=\"tweetTextarea_\"][contenteditable=\"true\"]",
            "textarea[data-testid^=\"tweetTextarea_\"]",
            "[role=\"dialog\"] [contenteditable=\"true\"][role=\"textbox\"]",
            "[role=\"dialog\"] textarea",
            "[role=\"dialog\"] [contenteditable=\"true\"]",
            "[contenteditable=\"true\"][role=\"textbox\"]");
    static final List<String> POST_BUTTON_SELECTORS = List.of(
            "[data-testid=\"tweetButton\"]",
            "[data-testid=\"tweetButtonInline\"]",
            "[role=\"dialog\"] button[data-testid*=\"tweetButton\"]");
    static final List<String> FILE_INPUT_SELECTORS = List.of(
            "input[data-testid=\"fileInput\"]",
            "[role=\"dialog\"] input[type=\"file\"]",
            "input[type=\"file\"][accept*=\"image\"]",
            "input[type=\"file\"]");

    /** JS expression evaluating to the compose text box element, or null. */
    private static final String FIND_TEXTBOX = firstMatchExpression(TEXTBOX_SELECTORS);
    /** JS expression evaluating to the Post button element, or null. */
    private static final String FIND_POST_BUTTON = firstMatchExpression(POST_BUTTON_SELECTORS);

    /**
     * Collects what the page looks like when the text box cannot be found: the URL,
     * title and the attributes (never the text) of editable elements and of the
     * data-testids in the compose dialog, so a changed X UI can be fixed from a log.
     */
    private static final String PAGE_DIAGNOSTICS_EXPRESSION =
            "(function(){function d(e){return {tag:e.tagName.toLowerCase(),"
                    + "testid:e.getAttribute('data-testid'),role:e.getAttribute('role'),"
                    + "contenteditable:e.getAttribute('contenteditable'),"
                    + "placeholder:e.getAttribute('placeholder')||e.getAttribute('aria-placeholder')};}"
                    + "var editable=[].slice.call(document.querySelectorAll("
                    + "'[contenteditable],textarea,[role=\"textbox\"],input[type=\"file\"]')).slice(0,20).map(d);"
                    + "var dlg=document.querySelector('[role=\"dialog\"]');"
                    + "var ids=[].slice.call((dlg||document).querySelectorAll('[data-testid]'))"
                    + ".map(function(e){return e.tagName.toLowerCase()+'#'+e.getAttribute('data-testid');}).slice(0,80);"
                    + "return JSON.stringify({url:location.href,title:document.title,"
                    + "readyState:document.readyState,dialog:!!dlg,editable:editable,testids:ids});})()";

    private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(20);
    private static final Duration COMPOSE_LOAD_TIMEOUT = Duration.ofSeconds(40);
    private static final Duration UPLOAD_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration MANUAL_POST_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(500);

    private Process browserProcess;
    /** The last error a page evaluation hit, kept for the failure log (evaluations themselves swallow it). */
    private String lastEvaluateError;

    public ClixService.PostResult post(String text, List<Path> imagePaths) {
        Path browser = ChromiumBrowserLocator.locate().orElse(null);
        if (browser == null) {
            return ClixService.PostResult.failed("Chrome または Edge が見つかりません。");
        }

        Path profileDir = AppPaths.twitterChromeProfileDir();
        try {
            Files.createDirectories(profileDir);
            ChromiumProfileLock.waitForProfileUnlock(profileDir);
            ChromiumProfileLock.clearDebugArtifacts(profileDir);

            browserProcess = ChromiumLauncher.launch(browser, profileDir, true, List.of(
                    "--remote-debugging-port=0",
                    "--window-size=1000,800",
                    "about:blank"));

            int debugPort = ChromiumDevToolsClient.waitForDebugPort(profileDir, STARTUP_TIMEOUT);
            return runComposeFlow(debugPort, text, imagePaths);
        } catch (Exception e) {
            return ClixService.PostResult.failed("ブラウザ投稿に失敗しました: " + e.getMessage());
        } finally {
            stopBrowser();
            try {
                ChromiumProfileLock.waitForProfileUnlock(profileDir);
            } catch (Exception e) {
                LOG.log(Level.FINE, "Failed while waiting for Twitter Chrome profile unlock", e);
            }
        }
    }

    private ClixService.PostResult runComposeFlow(int debugPort, String text, List<Path> imagePaths) throws Exception {
        ChromiumDevToolsClient devTools = new ChromiumDevToolsClient(debugPort);
        try (ChromiumCdpSession session = devTools.openSession("about:blank")) {
            session.send("Page.navigate", Map.of("url", COMPOSE_URL), COMMAND_TIMEOUT);

            long composeStart = System.currentTimeMillis();
            if (!waitUntil(session, COMPOSE_LOAD_TIMEOUT, "!!" + FIND_TEXTBOX)) {
                String evaluateError = lastEvaluateError;
                LOG.warning("Twitter compose text box not found after "
                        + (System.currentTimeMillis() - composeStart) + " ms. Last evaluate error: "
                        + evaluateError + " / Page: " + evaluateString(session, PAGE_DIAGNOSTICS_EXPRESSION));
                return ClixService.PostResult.failed(
                        "投稿画面の入力欄が見つかりませんでした。X の画面が変わったか、"
                                + "Twitter に再ログインが必要な可能性があります。");
            }
            LOG.info("Twitter compose text box found after "
                    + (System.currentTimeMillis() - composeStart) + " ms");
            String matchedSelector = evaluateString(session, matchedSelectorExpression());
            if (!TEXTBOX_SELECTORS.get(0).equals(matchedSelector)) {
                LOG.info("Twitter compose text box matched fallback selector: " + matchedSelector
                        + " / " + evaluateString(session, PAGE_DIAGNOSTICS_EXPRESSION));
            }

            boolean focused = evaluateBoolean(session,
                    "(function(){var el=" + FIND_TEXTBOX + ";"
                            + "if(el){el.focus();return true;}return false;})()");
            if (!focused) {
                return ClixService.PostResult.failed("投稿本文の入力欄を操作できませんでした。");
            }
            // X restores an unsent draft when the compose page loads. Input.insertText
            // only inserts at the caret, so without clearing first, leftover text from
            // a previous attempt gets stuck together with the new text.
            evaluateBoolean(session,
                    "(function(){var el=" + FIND_TEXTBOX + ";"
                            + "if(!el){return false;}el.focus();"
                            + "if(typeof el.select==='function'){el.select();}"
                            + "else{document.execCommand('selectAll',false,null);}"
                            + "document.execCommand('delete',false,null);"
                            + "return true;})()");
            boolean plainTextarea = evaluateBoolean(session,
                    "(function(){var el=" + FIND_TEXTBOX + ";"
                            + "return !!el && el.tagName==='TEXTAREA';})()");
            insertComposeText(session, text, plainTextarea);

            if (imagePaths != null && !imagePaths.isEmpty()) {
                if (!attachImages(session, imagePaths)) {
                    return ClixService.PostResult.failed("画像の添付に失敗しました。");
                }
                String uploadError = waitForUploadToFinish(session);
                if (uploadError != null) {
                    return ClixService.PostResult.failed(uploadError);
                }
            }

            session.send("Page.bringToFront", Map.of(), COMMAND_TIMEOUT);

            return waitForManualPost(session);
        }
    }

    /**
     * The composer is pre-filled; the human at the keyboard reviews the tweet
     * and clicks Post themselves. We just watch for that to happen (or for
     * the window to be closed, meaning the user cancelled).
     */
    private ClixService.PostResult waitForManualPost(ChromiumCdpSession session) throws Exception {
        String confirmExpression =
                "(function(){var el=" + FIND_TEXTBOX + ";"
                        + "var toast=document.querySelector('[data-testid=\"toast\"]');"
                        + "if(!!toast || !el){return true;}"
                        + "var v=el.tagName==='TEXTAREA'?el.value:el.innerText;"
                        + "return (v||'').trim().length===0;})()";

        long deadline = System.currentTimeMillis() + MANUAL_POST_TIMEOUT.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (browserProcess == null || !browserProcess.isAlive()) {
                return ClixService.PostResult.failed("ブラウザが閉じられたため投稿をキャンセルしました。");
            }
            if (evaluateBoolean(session, confirmExpression)) {
                // Give the in-flight request a moment to actually complete before we
                // close the browser out from under it.
                Thread.sleep(1500);
                return ClixService.PostResult.ok("", "投稿完了（ブラウザで手動投稿）");
            }
            Thread.sleep(POLL_INTERVAL.toMillis());
        }
        return ClixService.PostResult.failed(
                "投稿の完了を確認できませんでした（" + MANUAL_POST_TIMEOUT.toMinutes() + "分待機）。"
                        + "ブラウザで「投稿」を押したか確認してください。");
    }

    /**
     * X's compose box is a Draft.js contenteditable. Reading the DOM
     * ({@code innerText}/{@code textContent}, or checking for Draft.js's own
     * {@code data-offset-key} block markers) to judge whether an insertion
     * "worked" turned out to be unreliable in both directions: a single
     * {@code Input.insertText} with embedded {@code \n} produced DOM that looked
     * completely correct (proper blocks, full text) but still lost line breaks
     * on actual submission, while this raw-Enter-key approach can leave the
     * visible box showing only the first line even when the real submitted text
     * is intact — the DOM render lags behind Draft.js's own internal state,
     * which is what actually gets serialized when the tweet is sent. So this
     * goes back to inserting each line separately with a real Enter keydown/keyup
     * between them, since that is what a genuine keystroke does and is least
     * likely to diverge from Draft.js's own model, even if the box does not
     * always re-render every line while composing.
     *
     * A plain {@code <textarea>} (which some X compose UIs use instead) keeps the
     * line breaks of a single insertion and does not turn a bare Enter keydown
     * into a newline, so there the whole text is inserted at once.
     */
    private void insertComposeText(ChromiumCdpSession session, String text, boolean plainTextarea)
            throws Exception {
        if (text == null || text.isEmpty()) {
            return;
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        if (plainTextarea) {
            session.send("Input.insertText", Map.of("text", normalized), COMMAND_TIMEOUT);
            return;
        }
        String[] lines = normalized.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                pressEnter(session);
            }
            if (!lines[i].isEmpty()) {
                session.send("Input.insertText", Map.of("text", lines[i]), COMMAND_TIMEOUT);
            }
        }
    }

    private void pressEnter(ChromiumCdpSession session) throws Exception {
        Map<String, Object> keyDown = Map.of(
                "type", "keyDown",
                "key", "Enter",
                "code", "Enter",
                "windowsVirtualKeyCode", 13,
                "nativeVirtualKeyCode", 13
        );
        Map<String, Object> keyUp = Map.of(
                "type", "keyUp",
                "key", "Enter",
                "code", "Enter",
                "windowsVirtualKeyCode", 13,
                "nativeVirtualKeyCode", 13
        );
        session.send("Input.dispatchKeyEvent", keyDown, COMMAND_TIMEOUT);
        session.send("Input.dispatchKeyEvent", keyUp, COMMAND_TIMEOUT);
    }

    private boolean attachImages(ChromiumCdpSession session, List<Path> imagePaths) throws Exception {
        session.send("DOM.enable", Map.of(), COMMAND_TIMEOUT);
        JsonNode document = session.send("DOM.getDocument", Map.of(), COMMAND_TIMEOUT);
        int rootNodeId = document.path("root").path("nodeId").asInt(0);
        if (rootNodeId == 0) {
            return false;
        }
        int fileInputNodeId = 0;
        for (String selector : FILE_INPUT_SELECTORS) {
            JsonNode queryResult = session.send("DOM.querySelector",
                    Map.of("nodeId", rootNodeId, "selector", selector), COMMAND_TIMEOUT);
            fileInputNodeId = queryResult.path("nodeId").asInt(0);
            if (fileInputNodeId != 0) {
                if (!selector.equals(FILE_INPUT_SELECTORS.get(0))) {
                    LOG.info("Twitter image input matched fallback selector: " + selector);
                }
                break;
            }
        }
        if (fileInputNodeId == 0) {
            LOG.warning("Twitter image input not found. Page: "
                    + evaluateString(session, PAGE_DIAGNOSTICS_EXPRESSION));
            return false;
        }

        List<String> absolutePaths = new ArrayList<>();
        for (Path path : imagePaths) {
            absolutePaths.add(path.toAbsolutePath().toString());
        }
        session.send("DOM.setFileInputFiles",
                Map.of("nodeId", fileInputNodeId, "files", absolutePaths), COMMAND_TIMEOUT);
        return true;
    }

    /**
     * Waits for attached images to finish uploading (the post button becoming enabled),
     * but also watches for X's own error toast (e.g. "画像を読み込めませんでした" for a
     * rejected file) so a real upload failure is reported with its actual message right
     * away instead of surfacing as an unexplained {@link #UPLOAD_TIMEOUT} timeout that
     * looks like a character-limit problem.
     *
     * If no Post button can be found at all (a changed X UI), the wait is not treated
     * as a failure: the images are attached and the user can judge the upload themselves.
     *
     * @return {@code null} on success, otherwise a failure message to report
     */
    private String waitForUploadToFinish(ChromiumCdpSession session) throws Exception {
        String toastTextExpression =
                "(function(){var t=document.querySelector('[data-testid=\"toast\"]');"
                        + "return t ? (t.innerText||'').trim() : '';})()";
        String buttonStateExpression =
                "(function(){var b=" + FIND_POST_BUTTON + ";"
                        + "if(!b){return 'none';}"
                        + "return (b.getAttribute('aria-disabled')==='true'||b.disabled)?'disabled':'enabled';})()";

        boolean buttonSeen = false;
        long deadline = System.currentTimeMillis() + UPLOAD_TIMEOUT.toMillis();
        while (System.currentTimeMillis() < deadline) {
            String toastText = evaluateString(session, toastTextExpression);
            if (toastText != null && !toastText.isBlank()) {
                return "画像のアップロードに失敗しました: " + toastText;
            }
            String state = evaluateString(session, buttonStateExpression);
            if ("enabled".equals(state)) {
                return null;
            }
            if ("disabled".equals(state)) {
                buttonSeen = true;
            }
            Thread.sleep(POLL_INTERVAL.toMillis());
        }
        if (!buttonSeen) {
            LOG.warning("Twitter post button not found; leaving the upload check to the user. Page: "
                    + evaluateString(session, PAGE_DIAGNOSTICS_EXPRESSION));
            return null;
        }
        return "画像のアップロード完了を確認できませんでした。";
    }

    /**
     * Builds a JS expression that returns the first element matching one of
     * {@code selectors}, tried in order (a single comma-joined selector would
     * instead return whichever match comes first in document order).
     */
    static String firstMatchExpression(List<String> selectors) {
        StringBuilder js = new StringBuilder("(function(){var s=[");
        for (int i = 0; i < selectors.size(); i++) {
            if (i > 0) {
                js.append(',');
            }
            js.append('\'').append(selectors.get(i).replace("\\", "\\\\").replace("'", "\\'")).append('\'');
        }
        js.append("];for(var i=0;i<s.length;i++){var e=document.querySelector(s[i]);if(e){return e;}}return null;})()");
        return js.toString();
    }

    /** JS expression returning the first {@link #TEXTBOX_SELECTORS} entry that matches, or null. */
    private static String matchedSelectorExpression() {
        return firstMatchExpression(TEXTBOX_SELECTORS)
                .replace("if(e){return e;}", "if(e){return s[i];}");
    }

    private String evaluateString(ChromiumCdpSession session, String expression) throws Exception {
        try {
            JsonNode result = session.send("Runtime.evaluate",
                    Map.of("expression", expression, "returnByValue", true), COMMAND_TIMEOUT);
            JsonNode value = result.path("result").path("value");
            recordEvaluateError(result);
            return value.isTextual() ? value.asText() : null;
        } catch (Exception e) {
            lastEvaluateError = e.toString();
            return null;
        }
    }

    private boolean waitUntil(ChromiumCdpSession session, Duration timeout, String expression)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            if (evaluateBoolean(session, expression)) {
                return true;
            }
            Thread.sleep(POLL_INTERVAL.toMillis());
        }
        return evaluateBoolean(session, expression);
    }

    private boolean evaluateBoolean(ChromiumCdpSession session, String expression) throws Exception {
        try {
            JsonNode result = session.send("Runtime.evaluate",
                    Map.of("expression", expression, "returnByValue", true), COMMAND_TIMEOUT);
            recordEvaluateError(result);
            return result.path("result").path("value").asBoolean(false);
        } catch (Exception e) {
            lastEvaluateError = e.toString();
            return false;
        }
    }

    /** Keeps a script error the page reported (Runtime.evaluate succeeds but carries exceptionDetails). */
    private void recordEvaluateError(JsonNode result) {
        JsonNode details = result.path("exceptionDetails");
        if (!details.isMissingNode()) {
            lastEvaluateError = details.path("exception").path("description").asText(details.toString());
        }
    }

    private void stopBrowser() {
        ProcessUtils.destroyProcessTree(browserProcess);
        browserProcess = null;
    }
}
