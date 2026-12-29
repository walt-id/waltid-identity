package id.walt.openid4vp.conformance.testplans.runner

import com.microsoft.playwright.Browser
import com.microsoft.playwright.BrowserContext
import com.microsoft.playwright.BrowserType
import com.microsoft.playwright.Locator
import com.microsoft.playwright.Page
import com.microsoft.playwright.Playwright
import com.microsoft.playwright.PlaywrightException
import com.microsoft.playwright.TimeoutError
import com.microsoft.playwright.options.WaitUntilState
import id.walt.openid4vp.conformance.testplans.http.conformanceGatewayStatuses
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

data class IssuerBrowserAutomationConfig(
    val enabled: Boolean,
    val username: String,
    val password: String,
    val timeoutSeconds: Long,
) {
    companion object {
        private const val PROPERTY_ENABLED = "openid4vci.conformance.browser-automation"
        private const val PROPERTY_USERNAME = "openid4vci.conformance.auth-username"
        private const val PROPERTY_PASSWORD = "openid4vci.conformance.auth-password"
        private const val PROPERTY_TIMEOUT_SECONDS = "openid4vci.conformance.auth-timeout-seconds"

        private const val ENV_ENABLED = "OPENID4VCI_CONFORMANCE_BROWSER_AUTOMATION"
        private const val ENV_USERNAME = "OPENID4VCI_CONFORMANCE_AUTH_USERNAME"
        private const val ENV_PASSWORD = "OPENID4VCI_CONFORMANCE_AUTH_PASSWORD"
        private const val ENV_TIMEOUT_SECONDS = "OPENID4VCI_CONFORMANCE_AUTH_TIMEOUT_SECONDS"

        private const val DEFAULT_USERNAME = "jane@walt.id"
        private const val DEFAULT_PASSWORD = "jane"
        private const val DEFAULT_TIMEOUT_SECONDS = 90L

        fun fromEnvironment(): IssuerBrowserAutomationConfig = IssuerBrowserAutomationConfig(
            enabled = bool(PROPERTY_ENABLED, ENV_ENABLED),
            username = value(PROPERTY_USERNAME, ENV_USERNAME) ?: DEFAULT_USERNAME,
            password = value(PROPERTY_PASSWORD, ENV_PASSWORD) ?: DEFAULT_PASSWORD,
            timeoutSeconds = value(PROPERTY_TIMEOUT_SECONDS, ENV_TIMEOUT_SECONDS)?.toLongOrNull()?.coerceAtLeast(1)
                ?: DEFAULT_TIMEOUT_SECONDS,
        )

        private fun bool(property: String, env: String): Boolean =
            value(property, env)
                ?.let { it.equals("true", ignoreCase = true) || it == "1" || it.equals("yes", ignoreCase = true) }
                ?: false

        private fun value(property: String, env: String): String? =
            System.getProperty(property)?.trim()?.takeIf { it.isNotBlank() }
                ?: System.getenv(env)?.trim()?.takeIf { it.isNotBlank() }
    }
}

/** Launch the selected browser and reach the realm before creating any timed suite modules. */
internal fun checkIssuerBrowserReadiness(discoveryUrl: String) {
    ConformanceBrowser.open().use { browser ->
        val page = browser.page
        val options = Page.NavigateOptions().setTimeout(10_000.0)
        repeat(2) { attempt ->
            val response = try {
                page.navigate(discoveryUrl, options)
            } catch (_: PlaywrightException) {
                null // A Playwright call log can include the entire URL.
            }
            val status = response?.status()
            if (status == 200) {
                val metadata = runCatching { Json.parseToJsonElement(response.text()) as? JsonObject }.getOrNull()
                val endpoint = metadata?.get("authorization_endpoint") as? JsonPrimitive
                check(endpoint?.isString == true && endpoint.content.isNotBlank()) {
                    "Issuer browser preflight failed to discover the authorization endpoint"
                }
                println("Issuer browser preflight reached the authorization server")
                return
            }
            val reason = status?.let { "HTTP $it" } ?: "navigation failed"
            if (attempt == 1 || (status != null && status !in conformanceGatewayStatuses)) {
                error("Issuer browser preflight failed ($reason)")
            }
            println("Retrying authorization server discovery once ($reason)")
            page.waitForTimeout(1_000.0)
        }
    }
}

internal sealed interface IssuerBrowserDiagnostic {
    val safeSummary: String
    val transientBeforeLogin: Boolean get() = false
}

internal class IssuerBrowserFailure(
    details: String,
    override val safeSummary: String,
    override val transientBeforeLogin: Boolean,
) : IllegalStateException(details), IssuerBrowserDiagnostic

internal class IssuerBrowserTimeout(details: String, override val safeSummary: String) :
    TimeoutError(details), IssuerBrowserDiagnostic

internal class IssuerConformanceBrowserAutomation(
    private val config: IssuerBrowserAutomationConfig,
    private val conformanceHost: String,
    private val conformancePort: Int,
) {
    fun complete(interaction: BrowserInteraction, firstInteraction: Boolean = true) {
        val browser = ConformanceBrowser.open()
        val trace = IssuerNavigationTrace(firstInteraction && interaction.method == "GET")
        try {
            val page = browser.page
            trace.observe(page) { it.isConformanceSuiteUrl() || it.isIssuerCallback() }
            val timeoutMillis = Duration.ofSeconds(config.timeoutSeconds).toMillis()
            val timeoutAt = System.currentTimeMillis() + timeoutMillis
            page.setDefaultTimeout(timeoutMillis.toDouble())
            page.setDefaultNavigationTimeout(timeoutMillis.toDouble())

            println("Opening issuer conformance browser interaction")
            // The login DOM can be ready while unrelated page resources are still loading.
            openBrowserInteraction(page, interaction, WaitUntilState.DOMCONTENTLOADED)

            var loginSubmitted = false
            var nextProgressLogAt = 0L

            while (System.currentTimeMillis() < timeoutAt) {
                trace.checkNavigation(browser)
                val now = System.currentTimeMillis()
                val remainingMillis = (timeoutAt - now).coerceAtLeast(1).toDouble()
                page.setDefaultTimeout(remainingMillis)
                page.setDefaultNavigationTimeout(remainingMillis)
                val currentUrl = page.url().orEmpty()

                if (now >= nextProgressLogAt) {
                    println("Browser automation phase: ${trace.phase}")
                    nextProgressLogAt = now + 5_000
                }

                if (currentUrl.startsWith("chrome-error://") || currentUrl.startsWith("about:neterror")) {
                    trace.fail("browser displayed an error page")
                }

                if (currentUrl.isConformanceSuiteUrl()) {
                    if (!currentUrl.isConformanceSuiteCallbackUrl()) {
                        println("Browser returned to conformance suite")
                        return
                    }

                    if (browser.hasElement("#submission_complete")) {
                        println("Conformance callback submission completed")
                        return
                    }
                }

                if (browser.isQuickTunnelErrorPage(currentUrl)) trace.fail("tunnel error page")

                if (currentUrl.isIssuerCallback() && currentUrl.hasOAuthError()) {
                    trace.fail("issuer callback rejected authorization")
                }

                if (browser.hasLoginError()) trace.fail("login page rejected authorization")

                val submitButton = browser.firstVisibleEnabled("#kc-login")
                    ?: browser.firstVisibleEnabled("button[type='submit']")
                    ?: browser.firstVisibleEnabled("input[type='submit']")

                if (!loginSubmitted && submitButton != null) {
                    val usernameInput = browser.firstVisible("#username, input[name='username']")
                    val passwordInput = browser.firstVisible("#password, input[name='password']")
                    trace.startLogin()
                    if (usernameInput != null && passwordInput != null) {
                        usernameInput.fill(config.username)
                        passwordInput.fill(config.password)
                    }
                    submitButton.click()
                    loginSubmitted = true
                } else if (submitButton != null && currentUrl.needsContinuationClick()) {
                    submitButton.click()
                }

                page.waitForTimeout(250.0)
            }

            trace.fail("login timeout")
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            val timeout = if (ex is TimeoutError) config.timeoutSeconds * 1000 else null
            val currentUrl = runCatching { browserDiagnosticUrl(browser.page.url()) }.getOrDefault("<unavailable>")
            throw trace.failure(currentUrl, timeout)
        } finally {
            browser.close()
        }
    }

    private fun String.isConformanceSuiteUrl(): Boolean {
        val uri = runCatching { URI.create(this) }.getOrNull() ?: return false
        return uri.host == conformanceHost && effectivePort(uri) == conformancePort
    }

    private fun String.isConformanceSuiteCallbackUrl(): Boolean =
        runCatching { URI.create(this).path.endsWith("/callback") }.getOrDefault(false)

    private fun String.needsContinuationClick(): Boolean =
        contains("login-actions/consent") ||
            contains("login-actions/required-action") ||
            contains("login-actions/action-token")

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }
}

private fun ConformanceBrowser.hasLoginError(): Boolean =
    firstVisibleText(".alert-error, .kc-feedback-text, #input-error, .pf-c-alert__title, .pf-v5-c-alert__title") != null

private fun String.isIssuerCallback(): Boolean =
    runCatching { URI.create(this).path.endsWith("/openid4vci/callback") }.getOrDefault(false)

private fun String.hasOAuthError(): Boolean =
    runCatching { parseBrowserFormParameters(URI.create(this).rawQuery).any { it.first == "error" } }
        .getOrDefault(true)

/** Only fixed labels, allowlisted transport codes and numeric statuses cross the CI reporting boundary. */
private class IssuerNavigationTrace(private var eligible: Boolean) {
    private data class Event(val summary: String, val local: String)
    private val events = ArrayDeque<Event>()
    private var reason: String? = null
    private var transientFailure = false
    var phase = "authorization"
        private set

    private fun record(summary: String, local: String) {
        if (events.size == 12) events.removeFirst()
        events.addLast(Event(summary, local))
    }

    fun observe(page: Page, isCallback: (String) -> Boolean) {
        // Ignore subresources. A failed image does not mean the front channel failed.
        page.onRequest { request ->
            if (request.isNavigationRequest && request.frame() == page.mainFrame()) {
                val url = request.url()
                if (isCallback(url)) phase = "callback"
                if (request.method() != "GET" || phase != "authorization" || url.hasOAuthError()) eligible = false
                val method = request.method().takeIf { it == "GET" || it == "POST" } ?: "other"
                record("$method $phase", "$method ${browserDiagnosticUrl(url)}")
            }
        }
        page.onRequestFailed { request ->
            if (request.isNavigationRequest && request.frame() == page.mainFrame()) {
                val code = request.failure()?.removePrefix("net::")
                val safeCode = when (code) {
                    "ERR_CONNECTION_RESET", "NS_ERROR_NET_RESET", "ERR_NETWORK_CHANGED" -> {
                        transientFailure = true
                        code
                    }
                    "ERR_CONNECTION_REFUSED", "NS_ERROR_CONNECTION_REFUSED", "ERR_NAME_NOT_RESOLVED",
                    "NS_ERROR_UNKNOWN_HOST", "ERR_TIMED_OUT", "NS_ERROR_NET_TIMEOUT" -> code
                    else -> "transport failure"
                }
                record(safeCode, "FAILED ${request.method()} ${browserDiagnosticUrl(request.url())}: $safeCode")
                reason = "navigation failed"
            }
        }
        page.onResponse { response ->
            val request = response.request()
            if (request.isNavigationRequest && request.frame() == page.mainFrame()) {
                val status = response.status()
                record("HTTP $status", "HTTP $status ${browserDiagnosticUrl(response.url())}")
                if (status in conformanceGatewayStatuses) {
                    // A structured application error is not proof of a transport interruption.
                    val json = response.headers()["content-type"]?.substringBefore(';')?.contains("json", ignoreCase = true) == true
                    transientFailure = !json
                    reason = if (json) "application error" else "gateway failure"
                } else if (status >= 400) {
                    eligible = false
                }
            }
        }
    }

    fun startLogin() {
        phase = "login"
        eligible = false
    }

    fun checkNavigation(browser: ConformanceBrowser) {
        val failure = reason ?: return
        // An application can return a login rejection with HTTP 503.
        if (eligible && transientFailure && browser.hasLoginError()) fail("login page rejected authorization")
        error(failure)
    }

    fun fail(message: String): Nothing {
        eligible = false
        reason = message
        error(message)
    }

    fun failure(currentUrl: String, timeout: Long?): Exception {
        val detail = timeout?.let { "timeout after ${it}ms" } ?: reason ?: "browser interaction failed"
        val summary = "Browser $phase: $detail. " + events.joinToString(" -> ") { it.summary }
        val local = "$summary Last browser URL: $currentUrl. " +
            "Recent main-frame navigation: ${events.joinToString(" -> ") { it.local }}"
        // Never attach the original exception. Its Playwright call log can contain OAuth parameters.
        return if (timeout != null) IssuerBrowserTimeout(local, summary)
        else IssuerBrowserFailure(local, summary, eligible && transientFailure)
    }
}

/** Keep the destination, never OAuth query/fragment values, user info, or embedded page content. */
internal fun browserDiagnosticUrl(url: String): String = runCatching {
    val uri = URI.create(url)
    when (uri.scheme?.lowercase()) {
        "http", "https" -> {
            require(uri.host != null)
            URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toASCIIString() +
                if (uri.rawQuery != null || uri.rawFragment != null) " [parameters redacted]" else ""
        }
        "chrome-error" -> "chrome-error://chromewebdata/"
        "about" -> "about:${uri.schemeSpecificPart.substringBefore('?').substringBefore('#')}"
        else -> "<non-HTTP URL>"
    }
}.getOrDefault("<unavailable URL>")

/**
 * Playwright wrapper shared by the issuer and wallet conformance automations.
 *
 * Nothing here is Keycloak-specific - it was named for the first authorization server it drove.
 * Kept `internal` so the wallet automation reuses this single wrapper rather than standing up a
 * second one.
 */
internal class ConformanceBrowser private constructor(
    private val playwright: Playwright,
    private val browser: Browser,
    private val context: BrowserContext,
    val page: Page,
) : AutoCloseable {

    fun firstVisible(selector: String): Locator? {
        val locator = page.locator(selector)
        return (0 until locator.count())
            .asSequence()
            .map { locator.nth(it) }
            .firstOrNull { candidate -> runCatching { candidate.isVisible }.getOrDefault(false) }
    }

    fun firstVisibleEnabled(selector: String): Locator? =
        firstVisible(selector)?.takeIf { candidate -> runCatching { candidate.isEnabled }.getOrDefault(false) }

    fun firstVisibleText(selector: String): String? =
        firstVisible(selector)
            ?.let { candidate -> runCatching { candidate.textContent()?.trim() }.getOrNull() }
            ?.takeIf { it.isNotBlank() }

    fun hasElement(selector: String): Boolean =
        runCatching { page.locator(selector).count() > 0 }.getOrDefault(false)

    fun isQuickTunnelErrorPage(url: String): Boolean {
        val host = runCatching { URI.create(url).host }.getOrNull()
        if (host?.endsWith(".trycloudflare.com", ignoreCase = true) != true) return false
        val title = runCatching { page.title() }.getOrDefault("")
        return title.contains("502") && title.contains("bad gateway", ignoreCase = true)
    }

    override fun close() {
        runCatching { context.close() }
        runCatching { browser.close() }
        playwright.close()
    }

    companion object {
        private const val PROPERTY_PLAYWRIGHT_BROWSER = "playwright.browser"
        private const val PROPERTY_PLAYWRIGHT_BROWSER_BIN = "playwright.browser-bin"
        private const val PROPERTY_PLAYWRIGHT_HEADLESS = "playwright.headless"

        private const val ENV_PLAYWRIGHT_BROWSER = "PLAYWRIGHT_BROWSER"
        private const val ENV_PLAYWRIGHT_BROWSER_BIN = "PLAYWRIGHT_BROWSER_BIN"
        private const val ENV_PLAYWRIGHT_HEADLESS = "PLAYWRIGHT_HEADLESS"

        fun open(): ConformanceBrowser {
            val browserName = PlaywrightBrowserName.fromEnv()
            val playwright = Playwright.create()
            return try {
                val browser = browserName.type(playwright).launch(
                    BrowserType.LaunchOptions()
                        .setHeadless(isHeadlessEnabled())
                        .setArgs(browserName.launchArgs())
                        .also { options ->
                            resolveBrowserBinaryPath(browserName)?.let { options.setExecutablePath(Path.of(it)) }
                        }
                )
                val context = browser.newContext(
                    Browser.NewContextOptions()
                        .setIgnoreHTTPSErrors(true)
                        .setViewportSize(1280, 800)
                        .setExtraHTTPHeaders(mapOf("ngrok-skip-browser-warning" to "true"))
                )
                ConformanceBrowser(
                    playwright = playwright,
                    browser = browser,
                    context = context,
                    page = context.newPage(),
                )
            } catch (ex: Throwable) {
                playwright.close()
                if (ex.isMissingPlaywrightBrowser()) {
                    throw IllegalStateException(
                        "Playwright browser is not installed. Run " +
                            "./gradlew :waltid-services:waltid-openid4vp-conformance-runners:installPlaywrightBrowsers first.",
                        ex
                    )
                }
                throw ex
            }
        }

        private fun isHeadlessEnabled(): Boolean =
            when (value(PROPERTY_PLAYWRIGHT_HEADLESS, ENV_PLAYWRIGHT_HEADLESS)?.lowercase()) {
                "true" -> true
                "false" -> false
                else -> true
            }

        private fun resolveBrowserBinaryPath(browser: PlaywrightBrowserName): String? = sequenceOf(
            value(PROPERTY_PLAYWRIGHT_BROWSER_BIN, ENV_PLAYWRIGHT_BROWSER_BIN),
            when (browser) {
                PlaywrightBrowserName.CHROMIUM -> value("playwright.chromium-bin", "CHROMIUM_BIN")
                    ?: value("playwright.chrome-bin", "CHROME_BIN")
                    ?: value("playwright.google-chrome-bin", "GOOGLE_CHROME_BIN")

                PlaywrightBrowserName.FIREFOX -> value("playwright.firefox-bin", "FIREFOX_BIN")
                PlaywrightBrowserName.WEBKIT -> value("playwright.webkit-bin", "WEBKIT_BIN")
            }
        )
            .filterNotNull()
            .firstOrNull { candidate ->
                runCatching {
                    val path = Path.of(candidate)
                    Files.isRegularFile(path) && Files.isExecutable(path)
                }.getOrDefault(false)
            }

        fun configuredBrowserName(): String? =
            value(PROPERTY_PLAYWRIGHT_BROWSER, ENV_PLAYWRIGHT_BROWSER)

        private fun value(property: String, env: String): String? =
            System.getProperty(property)?.trim()?.takeIf { it.isNotBlank() }
                ?: System.getenv(env)?.trim()?.takeIf { it.isNotBlank() }

        private fun Throwable.isMissingPlaywrightBrowser(): Boolean =
            generateSequence(this) { it.cause }.any { cause ->
                val message = cause.message.orEmpty()
                message.contains("Executable doesn't exist") ||
                    message.contains("playwright install", ignoreCase = true)
            }
    }
}

private enum class PlaywrightBrowserName {
    CHROMIUM,
    FIREFOX,
    WEBKIT;

    fun type(playwright: Playwright): BrowserType = when (this) {
        CHROMIUM -> playwright.chromium()
        FIREFOX -> playwright.firefox()
        WEBKIT -> playwright.webkit()
    }

    fun launchArgs(): List<String> = when (this) {
        CHROMIUM -> listOf(
            "--no-sandbox",
            "--disable-dev-shm-usage",
            "--disable-gpu",
            "--remote-debugging-port=0",
        )

        FIREFOX,
        WEBKIT -> emptyList()
    }

    companion object {
        fun fromEnv(): PlaywrightBrowserName = when (
            (ConformanceBrowser.configuredBrowserName() ?: "chromium").lowercase()
        ) {
            "chromium", "chrome" -> CHROMIUM
            "firefox" -> FIREFOX
            "webkit", "safari" -> WEBKIT
            else -> error("Unsupported PLAYWRIGHT_BROWSER value. Expected one of: chromium, firefox, webkit")
        }
    }
}
