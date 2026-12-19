package com.watermarkhu.mijn3park

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

open class TwoParkException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The saved credentials were rejected by the server (or none are stored).
 * Re-login with the same credentials is pointless: callers must log out.
 */
class AuthFailedException(message: String) : TwoParkException(message)

/** The session cookie expired or was lost: a fresh login may recover. */
class SessionExpiredException(message: String) : TwoParkException(message)

/**
 * The server could not be reached at all: a network/IO failure, a timeout, or
 * a 5xx/429 response. The whole service is considered down.
 */
class ApiUnavailableException(message: String, cause: Throwable? = null) : TwoParkException(message, cause)

/**
 * The server answered, but not in the shape this app expects: an unexpected
 * HTTP 4xx, malformed JSON, an unexpected status code, or a missing payload
 * key. The API contract has probably drifted.
 */
class ApiIncompatibleException(message: String) : TwoParkException(message)

/**
 * Where the 2Park session cookie is kept between app starts — the app's
 * "refresh token" (2Park has no OAuth-style token: the session cookie is it).
 * [Prefs] backs this with AES256-GCM encrypted preferences.
 */
interface SessionStore {
    /** The stored `name=value; …` cookie, or null when there is none. */
    fun load(): String?

    /** Keep [cookie], or pass null to forget the session. */
    fun save(cookie: String?)
}

fun normalizePlate(plate: String): String =
    plate.trim().uppercase(Locale.ROOT).replace("-", "").replace(" ", "")

data class Product(
    val id: String,
    val name: String,
    val category: String,
    val location: String?,
    val options: String = "",
    val categoryId: String = "",
) {
    val displayName: String
        get() = if (category.isNotBlank() && (category != name)) "$name ($category)" else name

    /** FLPN products have a fixed license plate bound to the permit. */
    val hasFixedPlate: Boolean
        get() = options.split("|").contains("FLPN")
}

data class Member(
    val plate: String,
    val nickname: String?,
    val active: Boolean = false,
)

/** One active parking action returned for a member/plate. */
data class ActiveAction(
    val id: String,
    val plate: String,
    val nickname: String?,
    val timeStart: String?,
    val timeEnd: String?,
    val location: String?,
)

data class ProductDetails(
    val members: List<Member>,
    /** Fixed plate bound to the permit (FLPN products), normalized. */
    val fixedPlate: String?,
    /**
     * True when the fixed plate is currently covered, i.e. no temporary
     * plate override (LPN action) is active. Mirrors the web app logic.
     */
    val fixedPlateActive: Boolean,
    /** Future planned (SCHEDULED) actions, each a single-day leg. */
    val plannedActions: List<PlannedAction> = emptyList(),
    /** Every currently active action across all members (one per active chain). */
    val activeActions: List<ActiveAction> = emptyList(),
)

/**
 * A future planned ("Gepland") parking action. The server only accepts plans
 * within a single calendar day, so longer sessions are stored as consecutive
 * legs and merged for display (see [Planning]).
 */
data class PlannedAction(
    val id: String,
    val plate: String,
    val nickname: String?,
    val timeStart: String,
    val timeEnd: String,
    val location: String?,
)

data class TopupForward(
    val url: String,
    val method: String,
    val parameters: List<Pair<String, String>>,
)

data class Balance(
    val amount: Double?,
    val currency: String,
    val lastModified: String?,
) {
    val formatted: String
        get() = amount?.let { String.format(Locale.forLanguageTag("nl-NL"), "%s %.2f", currency, it) } ?: "—"
}

/** One row of the parking history (`get_action_history.json`). */
data class ParkingAction(
    val id: String,
    val plate: String,
    val timeStart: String?,
    val timeEnd: String?,
    val location: String?,
    val cost: String?,
    val costUnit: String?,
    val state: String?,
    val chained: Boolean,
)

data class ActionHistoryPage(
    val startIndex: Int,
    val stopIndex: Int,
    val maxIndex: Int,
    val actions: List<ParkingAction>,
)

/** One row of the balance mutation history (`get_mutation_history.json`). */
data class Mutation(
    /** Server-provided label, e.g. "Afboeking" (debit) or "Bijschrijving" (credit). */
    val type: String,
    val amount: String,
    val unit: String,
    val date: String,
    val plate: String,
) {
    val isDebit: Boolean
        get() = type.equals("Afboeking", ignoreCase = true) || amount.toDoubleOrNull()?.let { it < 0 } == true
}

data class MutationHistoryPage(
    val startIndex: Int,
    val stopIndex: Int,
    val maxIndex: Int,
    val mutations: List<Mutation>,
)

/**
 * Async client for the undocumented mijn.2park.nl web endpoints.
 *
 * Session state is cookie based; the in-memory cookie jar lives as long as the
 * process. Credentials stay in encrypted prefs; every call transparently
 * re-authenticates when the session has expired, and failures caused by
 * rejected credentials surface as [AuthFailedException] so callers can log
 * the user out instead of retrying.
 */
class TwoParkApi {

    companion object {
        const val BASE_URL = "https://mijn.2park.nl"
        const val LOCALE = "nl_NL"

        // Hardcoded demo/review account. Logging in with these serves mock data
        // and makes no network calls. Not a real 2Park account.
        const val MOCK_EMAIL = "demo@mijn3park.example"
        const val MOCK_PASSWORD = "demo1234"
        private const val TIME_FORMAT = "dd-MM-yyyy HH:mm:ss"
        private const val DATE_FORMAT = "dd-MM-yyyy"
        private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        // Host whose session cookie survives between app starts.
        private val HOST = BASE_URL.toHttpUrlOrNull()?.host ?: "mijn.2park.nl"

        // Shared instance so MainActivity and ParkingService reuse one session.
        val instance: TwoParkApi by lazy { TwoParkApi() }

        fun nowTimestamp(): String =
            SimpleDateFormat(TIME_FORMAT, Locale.ROOT).format(Date())

        fun endOfTodayTimestamp(): String =
            SimpleDateFormat(DATE_FORMAT, Locale.ROOT).format(Date()) + " 23:59:59"
    }

    private val cookieStore = mutableMapOf<String, List<Cookie>>()

    /**
     * Persists the 2Park session cookie so a cold start can reuse the session
     * ("refresh token") instead of sending the password again. Installed by
     * [App] with the encrypted [Prefs]; null keeps it in memory only.
     */
    var sessionStore: SessionStore? = null

    /**
     * Where a silent sign-in gets its credentials when the session is gone.
     * Installed by [App] with the encrypted [Prefs].
     */
    var savedCredentials: (() -> Pair<String, String>?)? = null

    /** True once [restoreSession] consulted [sessionStore] in this process. */
    @Volatile
    private var sessionRestored = false

    private val client = OkHttpClient.Builder()
        .cookieJar(
            object : CookieJar {
                override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                    val merged = synchronized(cookieStore) {
                        val existing = cookieStore[url.host].orEmpty()
                            .filter { old -> cookies.none { it.name == old.name } }
                        (existing + cookies).also { cookieStore[url.host] = it }
                    }
                    if (url.host == HOST) persistSession(merged)
                }

                override fun loadForRequest(url: HttpUrl): List<Cookie> {
                    // Pick the persisted session back up before the first
                    // request of a cold start goes out.
                    if (url.host == HOST) restoreSession()
                    return synchronized(cookieStore) { cookieStore[url.host].orEmpty() }
                }
            },
        )
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // Shares the cookie jar but does not auto-follow redirects, so the payment
    // provider's redirect URL can be captured and opened in the system browser.
    private val noRedirectClient = client.newBuilder()
        .followRedirects(followRedirects = false)
        .followSslRedirects(false)
        .build()

    /** Keep [cookies] for the next app start. */
    private fun persistSession(cookies: List<Cookie>) {
        sessionStore?.save(SessionCookie.encode(cookies.map { it.name to it.value }))
    }

    /**
     * Load the persisted session cookie into the jar once per process, and report
     * whether there is one to try. It is not validated here: the first request
     * does that, and [withAuthRetry] signs in with the saved credentials when
     * 2Park has forgotten the session.
     */
    private fun restoreSession(): Boolean {
        if (!sessionRestored) {
            sessionRestored = true
            val raw = sessionStore?.load().orEmpty()
            if (raw.isNotBlank()) {
                val restored = SessionCookie.decode(raw).mapNotNull { (name, value) ->
                    runCatching {
                        Cookie.Builder()
                            .domain(HOST)
                            .path("/")
                            .name(name)
                            .value(value)
                            .httpOnly()
                            .secure()
                            .build()
                    }.getOrNull()
                }
                if (restored.isNotEmpty()) {
                    synchronized(cookieStore) {
                        val existing = cookieStore[HOST].orEmpty()
                            .filter { old -> restored.none { it.name == old.name } }
                        cookieStore[HOST] = existing + restored
                    }
                }
            }
        }
        return synchronized(cookieStore) { cookieStore[HOST].orEmpty().isNotEmpty() }
    }

    /** Forget the session everywhere: cookie jar, persisted store, login flag. */
    private fun dropSession() {
        synchronized(cookieStore) { cookieStore.clear() }
        sessionRestored = true
        sessionStore?.save(null)
        loggedIn = false
    }

    private val loginMutex = Mutex()

    @Volatile
    private var loggedIn = false

    /** True while the hardcoded demo account is signed in (no network calls). */
    @Volatile
    var mock = false
        private set

    private var mockBackend = MockBackend()

    var email: String = ""
    var password: String = ""

    private suspend fun postForm(endpoint: String, fields: Map<String, String>): JSONObject {
        val body = FormBody.Builder().apply {
            fields.forEach { (k, v) -> add(k, v) }
        }.build()
        return postBody(endpoint, body)
    }

    /**
     * POST a body verbatim. Used by the login request, which must reproduce the
     * 2Park website's `encodeURI` body instead of RFC form encoding (see
     * [WebForm]); every other endpoint goes through [postForm].
     */
    private suspend fun postRawForm(endpoint: String, body: String): JSONObject =
        postBody(endpoint, body.toRequestBody(FORM_MEDIA_TYPE))

    private suspend fun postBody(endpoint: String, body: RequestBody): JSONObject =
        withContext(Dispatchers.IO) {
            val url = "$BASE_URL/gsmpark-app-www/json/$endpoint"
            val request = Request.Builder()
                .url(url)
                .post(body)
                .header("Accept", "*/*")
                .header("Origin", BASE_URL)
                .header("Referer", "$BASE_URL/")
                .header("User-Agent", "Mozilla/5.0")
                .build()

            val callResponse = try {
                client.newCall(request).execute()
            } catch (e: IOException) {
                throw ApiUnavailableException("Cannot reach 2Park ($endpoint)", e)
            }
            callResponse.use { response ->
                if (!response.isSuccessful) {
                    when {
                        (response.code == 401) || (response.code == 403) ->
                            throw SessionExpiredException("HTTP ${response.code} for $endpoint")
                        (response.code >= 500) || (response.code == 429) ->
                            throw ApiUnavailableException("HTTP ${response.code} for $endpoint")
                        else ->
                            throw ApiIncompatibleException("HTTP ${response.code} for $endpoint")
                    }
                }
                val text = response.body?.string()
                    ?: throw ApiIncompatibleException("Empty response from $endpoint")
                try {
                    JSONObject(text)
                } catch (_: Exception) {
                    throw ApiIncompatibleException("Invalid JSON from $endpoint")
                }
            }
        }

    private fun assertOk(payload: JSONObject, expectedMinor: String? = null) {
        val status = payload.optJSONObject("status") ?: JSONObject()
        val code = status.optJSONObject("code") ?: JSONObject()
        val major = code.optString("major")
        val minor = code.optString("minor")
        val message = status.optString("message")

        if (major != "OK") {
            if (minor == "SESSION_TIMEOUT") {
                throw SessionExpiredException("Session timeout for 2Park")
            }
            throw ApiIncompatibleException("2Park error: major=$major, minor=$minor, message=$message")
        }
        if (expectedMinor != null && minor != expectedMinor) {
            throw ApiIncompatibleException("Unexpected 2Park status: expected $expectedMinor, got $minor")
        }
    }

    /** Explicit sign-in from the login screen. */
    suspend fun login(email: String, password: String) {
        this.email = email
        this.password = password
        mock = false
        loginMutex.withLock { doLogin() }
    }

    /**
     * Startup gate for the activity and the parking service: reuse the persisted
     * session ("refresh token") first, then sign in silently with the saved
     * credentials. Throws [AuthFailedException] only when both are unusable —
     * that is what sends the user to the login screen.
     */
    suspend fun ensureSession() {
        if (loggedIn) return
        loginMutex.withLock {
            if (loggedIn) return
            if (restoreSession()) {
                // Optimistic: [withAuthRetry] signs in with the saved
                // credentials if 2Park has forgotten this session.
                loggedIn = true
                return
            }
            doLogin()
        }
    }

    private suspend fun doLogin() {
        // The startup path carries no in-memory credentials: fall back to the
        // encrypted store, which is also where a re-login after a lost session
        // gets them from.
        if (email.isBlank() || password.isBlank()) {
            savedCredentials?.invoke()?.let { (mail, secret) ->
                email = mail
                password = secret
            }
        }
        if (email.isBlank() || password.isBlank()) {
            throw AuthFailedException("No credentials configured")
        }
        // Hardcoded demo account: serve mock data, never touch the network.
        if (email.trim().equals(MOCK_EMAIL, ignoreCase = true) && password == MOCK_PASSWORD) {
            mock = true
            loggedIn = true
            mockBackend = MockBackend()
            return
        }
        // The web client strips every '&' from typed input (see
        // [WebForm.loginPassword]), so the account's stored password holds
        // none. Reproduce that before building the body.
        val stored = WebForm.loginPassword(password)
        // Passwords are created through 2Park's own clients, which concatenate
        // the values and run encodeURI() over them. Reproduce that body first
        // so credentials containing '&' or '+' reach the server exactly as the
        // website sends them (see WebForm).
        var payload = postRawForm(
            "check_credentials.json",
            WebForm.body("email" to email, "password" to stored, "locale" to LOCALE),
        )
        if (isInvalidCredentials(payload) &&
            (stored != password ||
                WebForm.differsFromFormEncoding(email) ||
                WebForm.differsFromFormEncoding(password))
        ) {
            // Insurance for an account whose password was stored verbatim (i.e.
            // created by a client that keeps '&'): send the RFC form body once,
            // which percent-encodes '&' and '+' instead of letting them break
            // the field.
            payload = postForm(
                "check_credentials.json",
                mapOf("email" to email, "password" to password, "locale" to LOCALE),
            )
        }
        try {
            assertOk(payload, expectedMinor = "AUTHENTICATED")
        } catch (_: TwoParkException) {
            // Rejected by the server (wrong/changed password, revoked account):
            // retrying with the same credentials cannot succeed.
            throw AuthFailedException("Login rejected")
        }
        loggedIn = true
    }

    /** True when the login endpoint rejected the credentials (not a session error). */
    private fun isInvalidCredentials(payload: JSONObject): Boolean {
        val code = payload.optJSONObject("status")?.optJSONObject("code") ?: return false
        return code.optString("major") == "FAIL" && code.optString("minor") == "INVALID_CREDS"
    }

    private suspend fun ensureLoggedIn() {
        // A single policy for every entry point; see [ensureSession].
        ensureSession()
    }

    /**
     * Run [block]; when the failure is an expired session, log in once with
     * the saved credentials and retry. Auth failures, unavailable servers and
     * incompatible responses are never retried: they propagate so the caller
     * can react (log out, or show the appropriate failure screen).
     */
    private suspend fun <T> withAuthRetry(block: suspend () -> T): T {
        ensureLoggedIn()
        return try {
            block()
        } catch (e: SessionExpiredException) {
            // The session is dead: forget it (jar + store), so the retry signs
            // in with the saved credentials instead of replaying the cookie.
            dropSession()
            ensureLoggedIn()
            block()
        }
    }

    /** Drop the session: cookies, login flag and in-memory credentials. */
    fun logout() {
        dropSession()
        mock = false
        mockBackend = MockBackend()
        email = ""
        password = ""
    }

    private fun findDefaultLocation(product: JSONObject): String? {
        val groups = product.optJSONArray("pdt_parameter_groups") ?: return null
        for (i in 0 until groups.length()) {
            val group = groups.optJSONObject(i) ?: continue
            if (group.optString("pgp_label") != "START") continue
            val params = group.optJSONArray("pgp_parameters") ?: continue
            for (j in 0 until params.length()) {
                val param = params.optJSONObject(j) ?: continue
                if (param.optString("prr_label") == "LOCATION") {
                    return param.optString("prr_default_value").takeIf { it.isNotBlank() }
                }
            }
        }
        return null
    }

    suspend fun getProducts(): List<Product> = withAuthRetry {
        if (mock) return@withAuthRetry mockBackend.products()
        val payload = postForm("get_categories.json", mapOf("locale" to LOCALE))
        assertOk(payload, expectedMinor = "SUCCESS")

        val products = mutableListOf<Product>()
        val data = payload.optJSONObject("data")
            ?: throw ApiIncompatibleException("get_categories: missing data")
        val categories = data.optJSONArray("categories")
            ?: throw ApiIncompatibleException("get_categories: missing categories")
        for (i in 0 until categories.length()) {
            val category = categories.optJSONObject(i) ?: continue
            val categoryName = category.optString("cty_name")
            val categoryId = category.optString("cty_id")
            val ctyProducts = category.optJSONArray("cty_products") ?: continue
            for (j in 0 until ctyProducts.length()) {
                val product = ctyProducts.optJSONObject(j) ?: continue
                if (product.optString("pdt_is_blocked") == "true") continue
                val id = product.optString("pdt_id")
                if (id.isBlank()) continue
                products.add(
                    Product(
                        id = id,
                        name = product.optString("pdt_name"),
                        category = categoryName,
                        location = findDefaultLocation(product),
                        options = product.optString("pdt_options"),
                        categoryId = categoryId,
                    )
                )
            }
        }
        if (products.isEmpty()) throw ApiIncompatibleException("No usable 2Park product found")
        products
    }

    private suspend fun getProductDetails(productId: String): JSONObject = withAuthRetry {
        val payload = postForm(
            "get_category_product_details.json",
            mapOf("product_id" to productId, "locale" to LOCALE),
        )
        assertOk(payload, expectedMinor = "SUCCESS")
        payload
    }

    private fun extractParam(params: JSONArray?, label: String): String? =
        ActiveActionParser.paramByLabel(params, label)

    suspend fun getDetails(productId: String): ProductDetails {
        if (mock) return mockBackend.details(productId)
        val payload = getProductDetails(productId)
        val data = payload.optJSONObject("data")
            ?: throw ApiIncompatibleException("get_category_product_details: missing data")

        val members = mutableListOf<Member>()
        val plannedActions = mutableListOf<PlannedAction>()
        val activeActions = mutableListOf<ActiveAction>()
        val rawMembers = data.optJSONArray("pdt_members")
            ?: throw ApiIncompatibleException("get_category_product_details: missing pdt_members")
        for (i in 0 until rawMembers.length()) {
            val member = rawMembers.optJSONObject(i) ?: continue
            val plate = normalizePlate(member.optString("mbr_identifier"))
            val nickname = extractParam(member.optJSONArray("mbr_parameters"), "NICKNAME")
            val actions = member.optJSONArray("mbr_actions")
            val memberActive = ActiveActionParser.parse(actions, plate, nickname)
            activeActions.addAll(memberActive)
            members.add(
                Member(
                    plate = plate,
                    nickname = nickname,
                    active = memberActive.isNotEmpty(),
                )
            )
            // Future sessions: SCHEDULED actions (which the server auto-starts)
            // belong to the member. Mirrors how the web splits active vs planned.
            if (actions == null) continue
            for (j in 0 until actions.length()) {
                val scheduled = actions.optJSONObject(j) ?: continue
                if (scheduled.optString("atn_state") != "SCHEDULED") continue
                if (scheduled.optString("atn_chained") == "YES") continue
                val id = scheduled.optString("atn_id")
                if (id.isBlank()) continue
                val params = scheduled.optJSONArray("atn_parameters")
                plannedActions.add(
                    PlannedAction(
                        id = id,
                        plate = plate,
                        nickname = nickname,
                        timeStart = extractParam(params, "TIMESTART") ?: paramAt(params, 1).orEmpty(),
                        timeEnd = extractParam(params, "TIMEEND") ?: paramAt(params, 2).orEmpty(),
                        location = extractParam(params, "LOCATION") ?: paramAt(params, 3),
                    )
                )
            }
        }

        // FLPN products list the permit's fixed plate under pdt_identifications:
        // the idn_member with mbr_type "FLPN" is the fixed plate, and it is
        // covered whenever no LPN member of the identification is active.
        var fixedPlate: String? = null
        var overrideActive = false
        val identifications = data.optJSONArray("pdt_identifications") ?: JSONArray()
        for (i in 0 until identifications.length()) {
            val idnMembers = identifications.optJSONObject(i)
                ?.optJSONArray("idn_members") ?: continue
            for (j in 0 until idnMembers.length()) {
                val member = idnMembers.optJSONObject(j) ?: continue
                when (member.optString("mbr_type")) {
                    "FLPN" -> fixedPlate = normalizePlate(member.optString("mbr_identifier"))
                    "LPN" -> if (member.optString("mbr_active") == "YES") overrideActive = true
                }
            }
        }

        return ProductDetails(
            members = members,
            fixedPlate = fixedPlate?.takeIf { it.isNotBlank() },
            fixedPlateActive = fixedPlate != null && !overrideActive,
            plannedActions = plannedActions,
            activeActions = activeActions,
        )
    }

    suspend fun getMembers(productId: String): List<Member> = getDetails(productId).members

    suspend fun getBalance(productId: String): Balance = withAuthRetry {
        if (mock) return@withAuthRetry mockBackend.balance(productId)
        val payload = postForm(
            "get_balance.json",
            mapOf("product_id" to productId, "locale" to LOCALE),
        )
        assertOk(payload, expectedMinor = "SUCCESS")
        val params = payload.optJSONObject("data")
            ?.optJSONObject("balance")
            ?.optJSONArray("ble_parameters")
            ?: throw ApiIncompatibleException("get_balance: missing balance parameters")
        Balance(
            amount = extractParam(params, "AMOUNT")?.toDoubleOrNull(),
            currency = extractParam(params, "CURRENCY_DESC") ?: "€",
            lastModified = extractParam(params, "LAST_MODIFIED"),
        )
    }

    private fun paramAt(params: JSONArray?, index: Int): String? =
        ActiveActionParser.paramAt(params, index)

    /** Parking history, paged by [startIndex]/[stopIndex] (10 rows per page). */
    suspend fun getActionHistory(
        productId: String,
        startIndex: Int,
        stopIndex: Int,
    ): ActionHistoryPage = withAuthRetry {
        if (mock) return@withAuthRetry mockBackend.actionHistory(productId, startIndex, stopIndex)
        val payload = postForm(
            "get_action_history.json",
            mapOf(
                "product_id" to productId,
                "locale" to LOCALE,
                "startindex" to startIndex.toString(),
                "stopindex" to stopIndex.toString(),
            ),
        )
        assertOk(payload)
        val data = payload.optJSONObject("data")
            ?: throw ApiIncompatibleException("get_action_history: missing data")
        if (!data.has("maxindex")) {
            throw ApiIncompatibleException("get_action_history: missing maxindex")
        }
        val actions = mutableListOf<ParkingAction>()
        val raw = data.optJSONArray("actions") ?: JSONArray()
        for (i in 0 until raw.length()) {
            val action = raw.optJSONObject(i) ?: continue
            val params = action.optJSONArray("atn_parameters")
            val plate = extractParam(params, "MBR_IDENT") ?: paramAt(params, 0)
            actions.add(
                ParkingAction(
                    id = action.optString("atn_id"),
                    plate = normalizePlate(plate.orEmpty()),
                    timeStart = extractParam(params, "TIMESTART") ?: paramAt(params, 1),
                    timeEnd = extractParam(params, "TIMEEND") ?: paramAt(params, 2),
                    location = extractParam(params, "LOCATION") ?: paramAt(params, 3),
                    cost = extractParam(params, "COST") ?: paramAt(params, 4),
                    costUnit = paramAt(params, 5),
                    state = action.optString("atn_state").takeIf { it.isNotBlank() },
                    chained = action.optString("atn_chained") == "YES",
                )
            )
        }
        ActionHistoryPage(
            startIndex = data.optString("startindex").toIntOrNull() ?: startIndex,
            stopIndex = data.optString("stopindex").toIntOrNull() ?: stopIndex,
            maxIndex = data.optString("maxindex").toIntOrNull() ?: 0,
            actions = actions,
        )
    }

    /** Balance mutation history, paged by [startIndex]/[stopIndex]. */
    suspend fun getMutationHistory(
        productId: String,
        startIndex: Int,
        stopIndex: Int,
    ): MutationHistoryPage = withAuthRetry {
        if (mock) return@withAuthRetry mockBackend.mutationHistory(productId, startIndex, stopIndex)
        val payload = postForm(
            "get_mutation_history.json",
            mapOf(
                "product_id" to productId,
                "locale" to LOCALE,
                "startindex" to startIndex.toString(),
                "stopindex" to stopIndex.toString(),
            ),
        )
        assertOk(payload)
        val data = payload.optJSONObject("data")
            ?: throw ApiIncompatibleException("get_mutation_history: missing data")
        if (!data.has("maxindex")) {
            throw ApiIncompatibleException("get_mutation_history: missing maxindex")
        }
        val mutations = mutableListOf<Mutation>()
        val raw = data.optJSONArray("mutations") ?: JSONArray()
        for (i in 0 until raw.length()) {
            val mutation = raw.optJSONObject(i) ?: continue
            val params = mutation.optJSONArray("mtn_parameters")
            mutations.add(
                Mutation(
                    type = paramAt(params, 0).orEmpty(),
                    amount = paramAt(params, 1).orEmpty(),
                    unit = paramAt(params, 2).orEmpty(),
                    date = paramAt(params, 3).orEmpty(),
                    plate = normalizePlate(paramAt(params, 4).orEmpty()),
                )
            )
        }
        MutationHistoryPage(
            startIndex = data.optString("startindex").toIntOrNull() ?: startIndex,
            stopIndex = data.optString("stopindex").toIntOrNull() ?: stopIndex,
            maxIndex = data.optString("maxindex").toIntOrNull() ?: 0,
            mutations = mutations,
        )
    }

    suspend fun findActiveAction(productId: String, plate: String): ActiveAction? {
        val plateNorm = normalizePlate(plate)
        return getDetails(productId).activeActions.firstOrNull { it.plate == plateNorm }
    }

    suspend fun findActiveActionById(productId: String, actionId: String): ActiveAction? =
        getDetails(productId).activeActions.firstOrNull { it.id == actionId }

    /**
     * Start parking now until 23:59:59 today.
     *
     * The web API treats "today" differently from planning future days: a
     * simple start action always ends at midnight. Parking that must span
     * multiple days is handled by re-issuing a start action after midnight
     * (see [ParkingService]).
     *
     * Returns the newly started (verified) active action.
     */
    private val START_SKEW_MS = 5 * 60_000L

    suspend fun start(productId: String, location: String?, plate: String): ActiveAction {
        val plateNorm = normalizePlate(plate)
        if (mock) return mockBackend.start(productId, plateNorm, location)
        // Already active (started on the web, or auto-started from a planned
        // session): adopt the existing action instead of issuing a second start,
        // which the server rejects as PRK-0005.
        findActiveAction(productId, plateNorm)?.let { return it }
        val now = System.currentTimeMillis()
        postStartAction(productId, location, plateNorm, now, Planning.endOfDay(now))

        // Verify the action is actually active and fetch it. If the device
        // clock is a little ahead of the server's, the server files the start
        // as SCHEDULED for a moment before auto-starting it: accept that as a
        // started session (same id; the server activates it on its own).
        repeat(6) {
            val details = getDetails(productId)
            details.activeActions.firstOrNull { it.plate == plateNorm }?.let { return it }
            val limit = System.currentTimeMillis() + START_SKEW_MS
            details.plannedActions.firstOrNull {
                it.plate == plateNorm && Planning.parseTimestamp(it.timeStart) <= limit
            }?.let {
                return ActiveAction(it.id, it.plate, it.nickname, it.timeStart, it.timeEnd, it.location)
            }
            delay(1.seconds)
        }
        throw TwoParkException("Start not confirmed for $plateNorm")
    }

    /**
     * Plan a future session [startAt]..[endAt] for [plate].
     *
     * The web UI only accepts plans within a single calendar day, so
     * cross-midnight sessions are split into consecutive per-day legs (each
     * ending 23:59:59, the next starting 00:00:00, recursively for multi-day
     * plans). Returns the ids of the created legs.
     */
    suspend fun planAction(
        productId: String,
        location: String?,
        plate: String,
        startAt: Long,
        endAt: Long,
    ): List<String> {
        val plateNorm = normalizePlate(plate)
        if (mock) return mockBackend.plan(productId, plateNorm, startAt, endAt)
        val ids = mutableListOf<String>()
        for ((legStart, legEnd) in Planning.splitByDay(startAt, endAt)) {
            ids.add(planLeg(productId, location, plateNorm, legStart, legEnd))
        }
        return ids
    }

    private suspend fun planLeg(
        productId: String,
        location: String?,
        plate: String,
        startAt: Long,
        endAt: Long,
    ): String {
        postStartAction(productId, location, plate, startAt, endAt)
        // Verify the plan landed as a SCHEDULED action and fetch its id.
        val startFormatted = Planning.formatTimestamp(startAt)
        repeat(3) {
            val scheduled = getPlanned(productId).firstOrNull {
                (it.plate == plate) && (it.timeStart == startFormatted)
            }
            if (scheduled != null) return scheduled.id
            delay(1.seconds)
        }
        throw TwoParkException("Plan not confirmed for $plate")
    }

    /** Future planned (SCHEDULED) actions for the product, each a single-day leg. */
    suspend fun getPlanned(productId: String): List<PlannedAction> =
        if (mock) mockBackend.planned(productId) else getDetails(productId).plannedActions

    /** Remove a planned (scheduled) action. Same endpoint the website uses. */
    suspend fun cancelPlanned(productId: String, actionId: String) {
        if (mock) {
            mockBackend.cancelPlanned(productId, actionId)
            return
        }
        stopAction(productId, actionId)
    }

    /** POST a start action for an explicit window (immediate or planned). */
    private suspend fun postStartAction(
        productId: String,
        location: String?,
        plate: String,
        startAt: Long,
        endAt: Long,
    ) {
        val action = buildActionPayload(plate, startAt, endAt, location)
        withAuthRetry {
            val payload = postForm(
                "start_action.json",
                mapOf(
                    "data" to action.toString(),
                    "locale" to LOCALE,
                    "product_id" to productId,
                ),
            )
            assertOk(payload)
        }
    }

    private fun buildActionPayload(
        plate: String,
        startAt: Long,
        endAt: Long,
        location: String?,
    ): JSONObject = JSONObject().put(
        "action",
        JSONObject().put(
            "atn_parameters",
            JSONArray().apply {
                put(JSONObject().put("prr_label", "MBR_IDENT").put("prr_value", plate))
                put(
                    JSONObject().put("prr_label", "TIMESTART")
                        .put("prr_value", Planning.formatTimestamp(startAt))
                )
                put(
                    JSONObject().put("prr_label", "TIMEEND")
                        .put("prr_value", Planning.formatTimestamp(endAt))
                )
                put(JSONObject().put("prr_label", "LOCATION").put("prr_value", location ?: ""))
            }
        )
    )

    suspend fun stopAction(productId: String, actionId: String) {
        if (mock) {
            mockBackend.stopAction(productId, actionId)
            return
        }
        withAuthRetry {
            val payload = postForm(
                "stop_action.json",
                mapOf(
                    "action_id" to actionId,
                    "locale" to LOCALE,
                    "product_id" to productId,
                ),
            )
            assertOk(payload, expectedMinor = "SUCCESS")
        }
    }

    /** Available top-up amounts (PAY_AMOUNT values like "10.00"). */
    suspend fun getTopupOptions(productId: String): List<String> = withAuthRetry {
        if (mock) return@withAuthRetry mockBackend.topupOptions()
        val payload = postForm(
            "get_upgrade_units.json",
            mapOf(
                "product_id" to productId,
                "locale" to LOCALE,
                "startindex" to "1",
                "stopindex" to "20",
            ),
        )
        assertOk(payload, expectedMinor = "SUCCESS")
        val units = payload.optJSONObject("data")?.optJSONArray("upgrade_units") ?: JSONArray()
        val amounts = mutableListOf<String>()
        for (i in 0 until units.length()) {
            val params = units.optJSONObject(i)?.optJSONArray("uut_parameters") ?: continue
            extractParam(params, "PAY_AMOUNT")?.let { amounts.add(it) }
        }
        amounts
    }

    /**
     * Start a top-up payment. Returns the payment-provider forward data;
     * the caller must submit [TopupForward.parameters] as a form to
     * [TopupForward.url] (same as the website's hidden auto-submit form).
     */
    suspend fun startTopup(
        categoryId: String,
        productId: String,
        payAmount: String,
    ): TopupForward = withAuthRetry {
        if (mock) return@withAuthRetry mockBackend.startTopup(payAmount)
        val payload = postForm(
            "start_transaction.json",
            mapOf(
                "category_id" to categoryId,
                "locale" to LOCALE,
                "pay_amount" to payAmount,
                "product_id" to productId,
            ),
        )
        assertOk(payload)
        val data = payload.optJSONObject("data")
            ?: throw ApiIncompatibleException("No transaction data received")
        val url = data.optString("forwarding_url")
        if (url.isBlank()) throw ApiIncompatibleException("No payment URL received")

        val parameters = mutableListOf<Pair<String, String>>()
        val rawParams = data.optJSONArray("parameters") ?: JSONArray()
        for (i in 0 until rawParams.length()) {
            val param = rawParams.optJSONObject(i) ?: continue
            parameters.add(param.optString("prr_label") to param.optString("prr_value"))
        }
        TopupForward(
            url = url,
            method = data.optString("forwarding_method").ifBlank { "POST" },
            parameters = parameters,
        )
    }

    /**
     * Resolve a URL that can be opened in the system browser for [forward].
     *
     * The payment handoff is normally a form POST, which a browser Intent
     * cannot express. We therefore perform the initial request ourselves
     * (without following redirects) and return the payment provider's
     * redirect target. For GET handoffs we simply build the query URL.
     */
    suspend fun resolveTopupBrowserUrl(forward: TopupForward): String = withContext(Dispatchers.IO) {
        if (mock) return@withContext forward.url
        val base = forward.url.toHttpUrlOrNull()
            ?: throw ApiIncompatibleException("Invalid payment URL")

        if (forward.method.equals("GET", ignoreCase = true)) {
            val builder = base.newBuilder()
            forward.parameters.forEach { (k, v) -> builder.addQueryParameter(k, v) }
            return@withContext builder.build().toString()
        }

        val body = FormBody.Builder().apply {
            forward.parameters.forEach { (k, v) -> add(k, v) }
        }.build()
        val request = Request.Builder()
            .url(base)
            .post(body)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        // Follow redirects manually so we can capture the URL to hand to the
        // browser, and stop at the payment provider's landing page.
        var current: Request? = request
        var lastUrl = forward.url
        var hops = 0
        while (current != null && hops < 5) {
            val callResponse = try {
                noRedirectClient.newCall(current).execute()
            } catch (e: IOException) {
                throw ApiUnavailableException("Cannot reach payment provider", e)
            }
            callResponse.use { resp ->
                lastUrl = resp.request.url.toString()
                val location = resp.header("Location")
                if (resp.isRedirect && location != null) {
                    val next = resp.request.url.resolve(location)
                        ?: throw ApiIncompatibleException("Invalid payment redirect")
                    lastUrl = next.toString()
                    // Once we leave 2park, hand the provider URL to the browser.
                    val stillOn2park =
                        next.host == "2park.nl" || next.host.endsWith(".2park.nl")
                    if (next.host != base.host || !stillOn2park) {
                        current = null
                    } else {
                        current = Request.Builder().url(next).get()
                            .header("User-Agent", "Mozilla/5.0").build()
                        hops++
                    }
                } else {
                    current = null
                }
            }
        }
        lastUrl
    }

    /**
     * Add or remove a named plate (favorite) on the account.
     * Mirrors the web app: data={"favorite":{"fav_parameters":[{NICKNAME}],"action":add|remove,"mbr_ident":plate}}
     */
    private suspend fun handleFavorite(
        productId: String,
        action: String,
        plate: String,
        nickname: String?,
    ) {
        if (mock) {
            mockBackend.handleFavorite(productId, action, plate, nickname)
            return
        }
        val data = JSONObject().put(
            "favorite",
            JSONObject()
                .put(
                    "fav_parameters",
                    JSONArray().put(
                        JSONObject()
                            .put("prr_label", "NICKNAME")
                            .put("prr_value", nickname.orEmpty())
                    )
                )
                .put("action", action)
                .put("mbr_ident", normalizePlate(plate))
        )
        withAuthRetry {
            val payload = postForm(
                "handle_favorite.json",
                mapOf(
                    "data" to data.toString(),
                    "locale" to LOCALE,
                    "product_id" to productId,
                ),
            )
            assertOk(payload, expectedMinor = "SUCCESS")
        }
    }

    suspend fun addFavorite(productId: String, plate: String, nickname: String?) =
        handleFavorite(productId, "add", plate, nickname)

    suspend fun removeFavorite(productId: String, plate: String, nickname: String?) =
        handleFavorite(productId, "remove", plate, nickname)

    /** Stop any active action for [plate]. Returns true if something was stopped. */
    suspend fun stop(productId: String, plate: String): Boolean {
        val active = findActiveAction(productId, plate) ?: return false
        stopAction(productId, active.id)
        return true
    }
}
