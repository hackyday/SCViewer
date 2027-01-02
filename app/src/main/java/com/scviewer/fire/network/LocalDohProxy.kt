package com.scviewer.fire.network

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Risoluzione DNS dell'app tramite DNS-over-HTTPS (dns.google, fallback
 * Cloudflare) + proxy HTTP locale per i WebView dell'app.
 *
 * PERCHÉ: in Italia alcuni domini del sito vengono dirottati dal DNS del
 * provider verso la pagina di blocco AGCOM (es. 85.18.95.155). Il traffico
 * dell'app deve risolvere il vero IP senza dipendere dal DNS di sistema e
 * senza cambiare le impostazioni del telefono (Private DNS resta com'è).
 *
 * COME:
 *  - [dns] è un OkHttp [Dns] usato da tutti i client nativi dell'app
 *    (catalogo, wrapper, playlist, download, cast...);
 *  - il proxy locale (solo 127.0.0.1, porta effimera) viene impostato sui
 *    WebView del processo con ProxyController: Chromium apre un CONNECT verso
 *    127.0.0.1, il proxy risolve l'host via DoH e apre il tunnel TCP verso
 *    l'IP vero (TLS resta end-to-end, nessuna intercettazione).
 * Le altre app del telefono non sono toccate.
 */
object LocalDohProxy {

    private const val TAG = "LocalDohProxy"
    private const val CACHE_MIN_TTL_MS = 30_000L
    private const val CACHE_MAX_TTL_MS = 600_000L
    private const val NEGATIVE_TTL_MS = 15_000L
    private const val HEADER_LIMIT = 64 * 1024

    private val DOH_ENDPOINTS = listOf(
        "https://dns.google/resolve",
        "https://cloudflare-dns.com/dns-query"
    )

    private data class CacheEntry(val addresses: Array<InetAddress>, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val hostLocks = ConcurrentHashMap<String, Any>()

    /** Client per le query DoH: usa il DNS di sistema (dns.google non è
     *  filtrato) e NON [dns], per non ricadere su se stesso. */
    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val pool: ExecutorService by lazy {
        Executors.newCachedThreadPool { r ->
            Thread(r, "sctv-doh-proxy").apply { isDaemon = true }
        }
    }

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var started = false
    @Volatile var port: Int = 0
        private set

    /** Dns per i client OkHttp dell'app. */
    val dns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val addrs = resolve(hostname)
            if (addrs.isNotEmpty()) return addrs.toList()
            // DoH momentaneamente non disponibile: meglio il DNS di sistema
            // che un fallimento secco (es. API Movy, host non bloccati).
            val sys = runCatching { InetAddress.getAllByName(hostname) }.getOrNull()
            if (!sys.isNullOrEmpty()) return sys.toList()
            throw UnknownHostException("DoH: $hostname")
        }
    }

    /** Avvia il proxy locale e lo imposta sui WebView dell'app. Idempotente. */
    fun start(context: Context) {
        if (started) return
        synchronized(this) {
            if (started) return
            started = true
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                // Bind esplicito su IPv4: la regola ProxyConfig è 127.0.0.1 e
                // su Android getLoopbackAddress() può essere ::1 (v6-only),
                // rendendo la regola irraggiungibile (ERR_PROXY_CONNECTION_FAILED).
                ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                serverSocket = ss
                port = ss.localPort
                Thread({ acceptLoop(ss) }, "sctv-doh-accept").apply {
                    isDaemon = true
                    start()
                }
                Log.i(TAG, "proxy DoH locale su ${ss.localSocketAddress}")
            } catch (t: Throwable) {
                Log.w(TAG, "avvio proxy locale fallito", t)
            }
            installWebViewProxy(context.applicationContext)
        }
    }

    private fun installWebViewProxy(context: Context) {
        val p = port
        if (p <= 0) return
        try {
            val config = ProxyConfig.Builder()
                .addProxyRule("127.0.0.1:$p")
                .build()
            val main = ContextCompat.getMainExecutor(context)
            val done = Runnable { Log.i(TAG, "WebView proxy override attivo (127.0.0.1:$p)") }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                ProxyController.getInstance().setProxyOverride(config, main, done)
            } else {
                Handler(Looper.getMainLooper()).post {
                    ProxyController.getInstance().setProxyOverride(config, main, done)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ProxyController non disponibile", t)
        }
    }

    // ------------------------------------------------------------------ DoH

    /**
     * Risolve [hostname] via DoH. Se il DoH risponde (anche NXDOMAIN) il
     * risultato è autorevole; si ricade sul DNS di sistema SOLO se entrambi
     * gli endpoint DoH non rispondono (rete assente).
     */
    fun resolve(hostname: String): Array<InetAddress> {
        val host = hostname.trim().trimEnd('.').lowercase()
        if (host.isEmpty()) return emptyArray()
        if (isIpLiteral(host)) {
            return runCatching { arrayOf(InetAddress.getByName(host)) }.getOrDefault(emptyArray())
        }
        val now = System.currentTimeMillis()
        cache[host]?.let { if (it.expiresAt > now) return it.addresses }
        val lock = hostLocks.getOrPut(host) { Any() }
        synchronized(lock) {
            cache[host]?.let { if (it.expiresAt > now) return it.addresses }
            val doh = dohLookup(host)
            if (doh != null) {
                val ttl = if (doh.first.isEmpty()) NEGATIVE_TTL_MS else doh.second
                cache[host] = CacheEntry(doh.first, now + ttl)
                return doh.first
            }
            // DoH irraggiungibile: fallback al resolver di sistema.
            val sys = runCatching { InetAddress.getAllByName(host) }.getOrNull()
            if (!sys.isNullOrEmpty()) {
                cache[host] = CacheEntry(sys, now + NEGATIVE_TTL_MS)
                return sys
            }
            return emptyArray()
        }
    }

    private fun dohLookup(host: String): Pair<Array<InetAddress>, Long>? {
        for (endpoint in DOH_ENDPOINTS) {
            val found = LinkedHashSet<InetAddress>()
            var minTtl = 300
            var authoritative = false
            for (type in listOf("A", "AAAA")) {
                if (type == "AAAA" && found.isNotEmpty()) break
                val url = endpoint.toHttpUrlOrNull()?.newBuilder()
                    ?.addQueryParameter("name", host)
                    ?.addQueryParameter("type", type)
                    ?.build() ?: continue
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .header("User-Agent", "SCViewer-DoH/1")
                    .build()
                val body = try {
                    dohClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) null else resp.body?.string()
                    }
                } catch (t: Throwable) {
                    null
                } ?: continue
                val json = try { JSONObject(body) } catch (t: Throwable) { continue }
                val status = json.optInt("Status", -1)
                if (status != 0 && status != 3) continue
                authoritative = true
                if (status != 0) break
                val answers = json.optJSONArray("Answer") ?: continue
                val wantType = if (type == "A") 1 else 28
                for (i in 0 until answers.length()) {
                    val ans = answers.optJSONObject(i) ?: continue
                    if (ans.optInt("type") != wantType) continue
                    val data = ans.optString("data")
                    if (data.isBlank()) continue
                    val addr = runCatching { InetAddress.getByName(data) }.getOrNull() ?: continue
                    found.add(addr)
                    minTtl = minOf(minTtl, ans.optInt("TTL", 60))
                }
            }
            if (authoritative) {
                val ttl = minTtl.coerceIn(30, 600) * 1000L
                return found.toTypedArray() to ttl
            }
        }
        return null
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { p -> p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: 256) in 0..255 }
    }

    // ---------------------------------------------------------------- proxy

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (t: Throwable) {
                if (ss.isClosed) break
                continue
            }
            try {
                pool.execute { handleClient(client) }
            } catch (t: Throwable) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        var upstream: Socket? = null
        try {
            client.soTimeout = 15_000
            client.tcpNoDelay = true
            val input = BufferedInputStream(client.getInputStream(), 32 * 1024)
            val header = readHeaderBlock(input) ?: return
            val lines = header.split("\r\n")
            if (lines.isEmpty()) return
            val parts = lines[0].split(" ")
            if (parts.size < 3) {
                writeRaw(client.getOutputStream(), "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
                return
            }
            val method = parts[0].uppercase()
            val target = parts[1]
            if (method == "CONNECT") {
                val (host, port) = splitHostPort(target)
                if (host.isNullOrEmpty() || port !in 1..65535) {
                    writeRaw(client.getOutputStream(), "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
                    return
                }
                upstream = connectUpstream(host, port)
                if (upstream == null) {
                    writeRaw(client.getOutputStream(), "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
                    return
                }
                writeRaw(
                    client.getOutputStream(),
                    "HTTP/1.1 200 Connection Established\r\nProxy-Agent: SCViewer-DoH\r\n\r\n"
                )
                client.soTimeout = 0
                relay(client, upstream, input)
            } else {
                // HTTP in chiaro attraverso il proxy (origin-form o absolute-form).
                val hostHeader = lines.drop(1)
                    .firstOrNull { it.startsWith("Host:", ignoreCase = true) }
                    ?.substringAfter(':')?.trim()
                var host: String? = null
                var port = 80
                var path = target
                val lower = target.lowercase()
                if (lower.startsWith("http://")) {
                    val u = target.toHttpUrlOrNull()
                    if (u == null) {
                        writeRaw(client.getOutputStream(), "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
                        return
                    }
                    host = u.host
                    port = if (u.port > 0) u.port else 80
                    path = u.encodedPath + (u.encodedQuery?.let { "?$it" } ?: "")
                } else if (!hostHeader.isNullOrBlank()) {
                    val (h, p) = splitHostPort(hostHeader)
                    host = h
                    port = if (p > 0) p else 80
                }
                if (host.isNullOrEmpty()) {
                    writeRaw(client.getOutputStream(), "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n")
                    return
                }
                upstream = connectUpstream(host, port)
                if (upstream == null) {
                    writeRaw(client.getOutputStream(), "HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\n\r\n")
                    return
                }
                val sb = StringBuilder()
                sb.append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    if (line.isEmpty()) continue
                    val name = line.substringBefore(':').trim()
                    if (name.equals("Proxy-Connection", ignoreCase = true) ||
                        name.equals("Proxy-Authorization", ignoreCase = true)) continue
                    sb.append(line).append("\r\n")
                }
                sb.append("\r\n")
                writeRaw(upstream.getOutputStream(), sb.toString())
                client.soTimeout = 0
                relay(client, upstream, input)
            }
        } catch (t: Throwable) {
            Log.d(TAG, "connessione proxy chiusa: ${t.message}")
        } finally {
            runCatching { upstream?.close() }
            runCatching { client.close() }
        }
    }

    private fun connectUpstream(host: String, port: Int): Socket? {
        val addrs = resolve(host)
        for (addr in addrs) {
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(addr, port), 10_000)
                return s
            } catch (_: Throwable) { /* prossimo indirizzo */ }
        }
        // Ultima spiaggia: risoluzione di sistema (solo se il DoH ha fallito).
        if (addrs.isEmpty()) {
            return try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress(host, port), 10_000)
                s
            } catch (_: Throwable) {
                null
            }
        }
        return null
    }

    private fun relay(client: Socket, upstream: Socket, clientIn: InputStream) {
        val bothDone = CountDownLatch(2)
        val firstDone = CountDownLatch(1)
        val t1 = Thread({
            try { pump(clientIn, upstream.getOutputStream()) } catch (_: Throwable) {} finally {
                runCatching { upstream.shutdownOutput() }
                firstDone.countDown()
                bothDone.countDown()
            }
        }, "sctv-proxy-c2u").apply { isDaemon = true; start() }
        val t2 = Thread({
            try { pump(upstream.getInputStream(), client.getOutputStream()) } catch (_: Throwable) {} finally {
                runCatching { client.shutdownOutput() }
                firstDone.countDown()
                bothDone.countDown()
            }
        }, "sctv-proxy-u2c").apply { isDaemon = true; start() }
        // Se una direzione finisce e l'altra resta appesa (half-open), chiudi
        // entrambe dopo 10s per non lasciare thread/socket orfani.
        Thread({
            try {
                firstDone.await()
                if (!bothDone.await(10, TimeUnit.SECONDS)) {
                    runCatching { client.close() }
                    runCatching { upstream.close() }
                }
            } catch (_: Throwable) {}
        }, "sctv-proxy-watch").apply { isDaemon = true; start() }
        bothDone.await()
    }

    private fun pump(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(16 * 1024)
        while (true) {
            val n = src.read(buf)
            if (n < 0) break
            if (n > 0) {
                dst.write(buf, 0, n)
                dst.flush()
            }
        }
    }

    private fun readHeaderBlock(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < HEADER_LIMIT) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            when (state) {
                0 -> state = if (b == '\r'.code) 1 else 0
                1 -> state = when (b) {
                    '\n'.code -> 2
                    '\r'.code -> 1
                    else -> 0
                }
                2 -> state = when (b) {
                    '\r'.code -> 3
                    '\n'.code -> 0
                    else -> 0
                }
                else -> {
                    if (b == '\n'.code) return out.toString("ISO-8859-1")
                    state = if (b == '\r'.code) 3 else 0
                }
            }
        }
        return null
    }

    private fun splitHostPort(hostPort: String): Pair<String?, Int> {
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end < 0) return null to -1
            val host = hostPort.substring(1, end)
            val rest = hostPort.substring(end + 1)
            val port = if (rest.startsWith(":")) rest.substring(1).toIntOrNull() ?: -1 else 443
            return host to port
        }
        val i = hostPort.lastIndexOf(':')
        return if (i < 0) hostPort to 443
        else hostPort.substring(0, i) to (hostPort.substring(i + 1).toIntOrNull() ?: -1)
    }

    private fun writeRaw(out: OutputStream, text: String) {
        out.write(text.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }
}
