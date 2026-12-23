package com.scviewer.fire.data

import android.content.Context
import android.util.Log
import com.scviewer.fire.network.DomainFetcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.net.URI

/**
 * Owns the current streamingcommunity domain.
 *
 * Priority (highest first):
 *  1. Upstream domain from AstraeLabs/Domains (GitHub) when it was recently
 *     validated as working.
 *  2. User-provided domain (manually entered when everything else failed).
 *  3. Last successfully used domain (promoted from redirect / previous success).
 *
 * There is NO hardcoded fallback domain. If nothing works the UI must prompt
 * the user to enter a working domain; the last user-entered value is kept so
 * the next failure can fall back to it before re-prompting.
 *
 * When the GitHub domain starts working again it is preferred automatically
 * until it fails; then the user domain (if any) is tried and, if that also
 * fails, the user is prompted again.
 */
class DomainRepository private constructor(
    private val appContext: Context
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val cacheFile: File = File(appContext.filesDir, "domains.json")
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _current = MutableStateFlow<DomainsConfig?>(null)
    val current: StateFlow<DomainsConfig?> = _current.asStateFlow()

    /** Human-readable status for Settings + error UI. */
    data class DomainStatus(
        val activeUrl: String,
        val source: Source,
        val upstreamUrl: String?,
        val userUrl: String?,
        val lastSuccessAt: Long,
        val lastMessage: String,
        val needsUserInput: Boolean
    ) {
        enum class Source { UPSTREAM, USER, PROMOTED, NONE }
    }

    private val failedDomains = LinkedHashSet<String>()

    init {
        _current.value = loadFromDisk() ?: loadFromAsset()
        // Clear any ancient hardcoded fallback that may still be on disk.
        val primary = _current.value?.primary()
        if (primary != null && isKnownDeadFallback(primary)) {
            Log.w(TAG, "purging dead hardcoded fallback from cache: $primary")
            _current.value = DomainsConfig(streamingcommunity = null, updatedAt = 0L)
            saveToDisk(_current.value!!)
        }
    }

    // ------------------------------------------------------------------ public

    /**
     * Domain the rest of the app should use right now.
     * Order: validated upstream → user override → last promoted → empty.
     */
    fun currentDomain(): String {
        val upstream = upstreamDomain()?.takeIf { it.isNotBlank() && it !in failedDomains }
        if (upstream != null && isUpstreamPreferred()) return normalize(upstream)

        val user = userDomain()?.takeIf { it.isNotBlank() && it !in failedDomains }
        if (user != null) return normalize(user)

        val promoted = lastSuccessfulDomain()?.takeIf { it.isNotBlank() && it !in failedDomains }
        if (promoted != null) return normalize(promoted)

        // Last resort: upstream even if previously failed (fresh process may
        // succeed), then user, then whatever is in the config.
        upstreamDomain()?.takeIf { it.isNotBlank() }?.let { return normalize(it) }
        userDomain()?.takeIf { it.isNotBlank() }?.let { return normalize(it) }
        return normalize(_current.value?.primary().orEmpty())
    }

    fun getStatus(): DomainStatus {
        val active = currentDomain()
        val upstream = upstreamDomain()
        val user = userDomain()
        val source = when {
            active.isBlank() -> DomainStatus.Source.NONE
            upstream != null && hostsEqual(active, upstream) && isUpstreamPreferred() ->
                DomainStatus.Source.UPSTREAM
            user != null && hostsEqual(active, user) -> DomainStatus.Source.USER
            else -> DomainStatus.Source.PROMOTED
        }
        return DomainStatus(
            activeUrl = active,
            source = source,
            upstreamUrl = upstream,
            userUrl = user,
            lastSuccessAt = prefs.getLong(KEY_LAST_SUCCESS_AT, 0L),
            lastMessage = prefs.getString(KEY_LAST_MESSAGE, "").orEmpty(),
            needsUserInput = active.isBlank() || prefs.getBoolean(KEY_NEEDS_USER_INPUT, false)
        )
    }

    /** Persist a domain the user typed in. Immediately becomes the active one. */
    fun setUserDomain(raw: String): Boolean {
        val url = normalize(raw)
        if (!looksLikeDomain(url)) {
            setMessage("Dominio non valido: deve iniziare con https://")
            return false
        }
        prefs.edit()
            .putString(KEY_USER_DOMAIN, url)
            .putBoolean(KEY_NEEDS_USER_INPUT, false)
            .putBoolean(KEY_UPSTREAM_PREFERRED, false) // user override wins until upstream recovers
            .apply()
        failedDomains.remove(url)
        // Also promote into the in-memory / on-disk config so WebView & OkHttp
        // paths that read DomainsConfig see it immediately.
        val cfg = (_current.value ?: DomainsConfig()).copy(streamingcommunity = url)
        saveToDisk(cfg)
        _current.value = cfg
        setMessage("Dominio inserito manualmente: ${hostOf(url)}. Verrà usato finché il dominio ufficiale non torna disponibile.")
        Log.i(TAG, "user domain set: $url")
        return true
    }

    fun clearUserDomain() {
        prefs.edit().remove(KEY_USER_DOMAIN).apply()
        setMessage("Dominio manuale rimosso.")
    }

    fun userDomain(): String? =
        prefs.getString(KEY_USER_DOMAIN, null)?.takeIf { it.isNotBlank() }

    fun markDomainFailed(url: String?) {
        val host = url?.let { hostOf(it) } ?: return
        for (c in allCandidates()) {
            if (hostsEqual(c, url) || hostOf(c) == host) {
                failedDomains.add(normalize(c))
                Log.w(TAG, "domain failed -> $c (${failedDomains.size} in fail set)")
            }
        }
        // If the upstream just failed, stop preferring it.
        val upstream = upstreamDomain()
        if (upstream != null && hostsEqual(upstream, url)) {
            prefs.edit().putBoolean(KEY_UPSTREAM_PREFERRED, false).apply()
        }
        // If active domain is now among the failed set and we have nothing
        // left, ask the UI to prompt the user.
        val stillHaveCandidate = allCandidates().any { normalize(it) !in failedDomains }
        if (!stillHaveCandidate) {
            prefs.edit().putBoolean(KEY_NEEDS_USER_INPUT, true).apply()
            setMessage("Nessun dominio ufficiale o salvato funziona. Inserisci un dominio valido.")
        }
    }

    /** First non-failed candidate, or currentDomain() as last resort. */
    fun loadCandidate(): String {
        val list = allCandidates()
        return list.firstOrNull { normalize(it) !in failedDomains }
            ?: currentDomain()
    }

    /** All candidates in preference order (for multi-retry recovery). */
    fun allCandidates(): List<String> {
        val out = LinkedHashSet<String>()
        upstreamDomain()?.let { out.add(normalize(it)) }
        userDomain()?.let { out.add(normalize(it)) }
        lastSuccessfulDomain()?.let { out.add(normalize(it)) }
        _current.value?.primary()?.takeIf { it.isNotBlank() }?.let { out.add(normalize(it)) }
        // Keep a short dynamic list of recent mirrors that once worked; no
        // longer ship a long hardcoded list of dead TLDs.
        for (m in recentMirrors()) {
            out.add(normalize(m))
        }
        return out.filter { it.isNotBlank() }
    }

    /**
     * Online refresh from AstraeLabs/Domains. On success the new upstream is
     * stored and, if it responds, becomes preferred again (automatic switch
     * back from a user domain).
     */
    suspend fun refreshOnline(): Result<String> = withContext(Dispatchers.IO) {
        // 1) AstraeLabs/Domains on GitHub
        val fetched = DomainFetcher.fetchOnline()
        if (fetched != null) {
            val freshPrimary = fetched.primary()?.takeIf { it.isNotBlank() }
            if (freshPrimary != null) {
                val normalized = normalize(freshPrimary)
                if (!hostsEqual(normalized, currentDomain())) {
                    failedDomains.remove(normalized)
                }
                saveToDisk(fetched)
                _current.value = fetched
                prefs.edit()
                    .putString(KEY_UPSTREAM_DOMAIN, normalized)
                    .putLong(KEY_UPSTREAM_FETCHED_AT, System.currentTimeMillis())
                    .putBoolean(KEY_UPSTREAM_PREFERRED, true)
                    .apply()
                setMessage("Lista domini aggiornata da GitHub: ${hostOf(normalized)}")
                return@withContext Result.success(normalized)
            }
        }
        // 2) Portal scrape (streaming-community.fly) before giving up
        val portal = tryDiscoverFromPortal()
        if (portal != null) {
            return@withContext Result.success(portal)
        }
        Result.failure(IllegalStateException("domain fetch unavailable"))
    }

    /**
     * Scrape https://www.streaming-community.fly/ for a StreamingCommunity link.
     * On success the domain is promoted as upstream and returned normalized.
     * Called before prompting the user for a manual URL.
     */
    suspend fun tryDiscoverFromPortal(): String? = withContext(Dispatchers.IO) {
        val raw = DomainFetcher.discoverFromPortal() ?: return@withContext null
        val normalized = normalize(raw)
        if (!looksLikeDomain(normalized)) return@withContext null
        failedDomains.remove(normalized)
        prefs.edit()
            .putString(KEY_UPSTREAM_DOMAIN, normalized)
            .putLong(KEY_UPSTREAM_FETCHED_AT, System.currentTimeMillis())
            .putBoolean(KEY_UPSTREAM_PREFERRED, true)
            .putBoolean(KEY_NEEDS_USER_INPUT, false)
            .apply()
        val cfg = (_current.value ?: DomainsConfig()).copy(streamingcommunity = normalized)
        saveToDisk(cfg)
        _current.value = cfg
        setMessage("Dominio trovato su streaming-community.fly: ${hostOf(normalized)}")
        Log.i(TAG, "portal discovery: $normalized")
        normalized
    }

    /**
     * Called after a *successful* catalogue / page fetch. Records the domain
     * as working. If it matches the upstream candidate, prefer upstream again
     * (auto switch-back from user domain).
     */
    fun markDomainWorking(url: String?) {
        val u = url?.takeIf { it.isNotBlank() } ?: return
        val n = normalize(u)
        failedDomains.remove(n)
        prefs.edit()
            .putString(KEY_LAST_SUCCESS, n)
            .putLong(KEY_LAST_SUCCESS_AT, System.currentTimeMillis())
            .putBoolean(KEY_NEEDS_USER_INPUT, false)
            .apply()
        val upstream = upstreamDomain()
        if (upstream != null && hostsEqual(n, upstream)) {
            prefs.edit().putBoolean(KEY_UPSTREAM_PREFERRED, true).apply()
            setMessage("Dominio ufficiale attivo: ${hostOf(n)}")
        } else if (userDomain() != null && hostsEqual(n, userDomain())) {
            setMessage("Dominio manuale attivo: ${hostOf(n)}")
        } else {
            setMessage("Dominio attivo: ${hostOf(n)}")
        }
        // Promote into config so next cold start is fast.
        val cfg = (_current.value ?: DomainsConfig()).copy(streamingcommunity = n)
        if (_current.value?.primary() != n) {
            saveToDisk(cfg)
            _current.value = cfg
        }
    }

    /** WebView landed on a different origin (301 / JS). Promote it. */
    fun promoteRedirect(origin: String) {
        val n = normalize(origin)
        if (n.isBlank() || hostsEqual(n, currentDomain())) return
        Log.i(TAG, "dominio promosso dal redirect: $n (era ${currentDomain()})")
        failedDomains.clear()
        markDomainWorking(n)
    }

    /** True when the UI should show the "inserisci dominio" prompt. */
    fun needsUserInput(): Boolean = getStatus().needsUserInput || currentDomain().isBlank()

    fun setNeedsUserInput(value: Boolean) {
        prefs.edit().putBoolean(KEY_NEEDS_USER_INPUT, value).apply()
        if (value) setMessage("GitHub e streaming-community.fly non hanno un dominio funzionante. Inserisci un URL valido (es. https://streamingcommunityz.eat/).")
    }

    fun setMessage(msg: String) {
        prefs.edit().putString(KEY_LAST_MESSAGE, msg).apply()
        Log.i(TAG, "status: $msg")
    }

    // ------------------------------------------------------------------ private

    private fun upstreamDomain(): String? {
        val fromPrefs = prefs.getString(KEY_UPSTREAM_DOMAIN, null)?.takeIf { it.isNotBlank() }
        if (fromPrefs != null) return normalize(fromPrefs)
        return _current.value?.primary()?.takeIf { it.isNotBlank() && !isKnownDeadFallback(it) }
            ?.let { normalize(it) }
    }

    private fun isUpstreamPreferred(): Boolean =
        prefs.getBoolean(KEY_UPSTREAM_PREFERRED, true)

    private fun lastSuccessfulDomain(): String? =
        prefs.getString(KEY_LAST_SUCCESS, null)?.takeIf { it.isNotBlank() }

    private fun recentMirrors(): List<String> {
        // Dynamic short list: last success + user + anything currently in config.
        // Intentionally does NOT ship a long list of historically dead TLDs.
        return emptyList()
    }

    private fun isKnownDeadFallback(url: String): Boolean {
        val host = hostOf(url).lowercase()
        // The old hardcoded asset value and other permanently rotated TLDs.
        return host in setOf(
            "streamingcommunityz.dad",
            "streamingcommunityz.build",
            "streamingcommunityz.day",
            "streamingcommunityz.boo",
            "streamingcommunityz.nexus"
        )
    }

    private fun loadFromDisk(): DomainsConfig? = runCatching {
        if (!cacheFile.exists()) return null
        val text = cacheFile.readText()
        if (text.isBlank()) return null
        json.decodeFromString<DomainsConfig>(text)
    }.getOrNull()

    private fun loadFromAsset(): DomainsConfig? = runCatching {
        // Asset is kept only for first-run shape compatibility; its URL is
        // treated as untrusted and will be purged if it is a known-dead TLD.
        val text = appContext.assets.open("domains.json").bufferedReader().use { it.readText() }
        json.decodeFromString<DomainsConfig>(text)
    }.getOrNull()

    private fun saveToDisk(cfg: DomainsConfig) {
        cacheFile.parentFile?.mkdirs()
        cacheFile.writeText(json.encodeToString(DomainsConfig.serializer(), cfg))
    }

    companion object {
        private const val TAG = "DomainRepository"
        private const val PREFS = "sc_domain_repo"
        private const val KEY_USER_DOMAIN = "user_domain"
        private const val KEY_UPSTREAM_DOMAIN = "upstream_domain"
        private const val KEY_UPSTREAM_FETCHED_AT = "upstream_fetched_at"
        private const val KEY_UPSTREAM_PREFERRED = "upstream_preferred"
        private const val KEY_LAST_SUCCESS = "last_success_domain"
        private const val KEY_LAST_SUCCESS_AT = "last_success_at"
        private const val KEY_LAST_MESSAGE = "last_message"
        private const val KEY_NEEDS_USER_INPUT = "needs_user_input"

        @Volatile private var INSTANCE: DomainRepository? = null

        fun get(context: Context): DomainRepository =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: DomainRepository(context.applicationContext).also { INSTANCE = it }
            }

        fun normalize(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty()) return ""
            // Sempre HTTPS: un eventuale schema http:// viene promosso.
            s = "https://" + s.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "")
            if (!s.endsWith("/")) s = "$s/"
            return s
        }

        fun hostOf(url: String): String =
            runCatching { URI(url).host ?: url }.getOrDefault(url)

        fun hostsEqual(a: String?, b: String?): Boolean {
            if (a.isNullOrBlank() || b.isNullOrBlank()) return false
            return hostOf(a).equals(hostOf(b), ignoreCase = true)
        }

        fun looksLikeDomain(url: String): Boolean {
            if (!url.startsWith("https://")) return false
            val host = hostOf(url)
            return host.contains('.') && host.length >= 4
        }
    }
}
