package com.scviewer.fire.network

import android.content.Context
import android.util.Log
import android.webkit.CookieManager
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * CastMediaProxy (C2 — fix "il cast non funziona"): mini HTTP server sul
 * TELEFONO, bindato su 0.0.0.0, che serve al Chromecast il master HLS e
 * tutti i segmenti/chiavi, fetchandoli a monte dal CDN con le CREDENZIALI
 * del telefono.
 *
 * PERCHÉ: l'URL inviato al receiver oggi è il master HLS PUBBLICO del CDN,
 * ma il Chromecast NON passa dal DNS-over-HTTPS del telefono — in Italia il
 * DNS del router può dirottare i domini vixcloud verso il blocco AGCOM
 * (il telefono lo aggira con LocalDohProxy, il cast no). In più alcuni edge
 * vogliono i cookie della sessione sito e il Default Media Receiver vuole
 * header CORS che il CDN non manda. Risultato: receiver idle/ERROR e il
 * cast "non funziona" senza nessuna indicazione.
 *
 * COME: castPlay risolve il master (StreamResolver) e invece di passare al
 * receiver l'URL CDN passa `http://<ip-lan-telefono>:<port>/c/<sid>/m`:
 *  - GET /c/<sid>/m         → fetch master upstream, RISCRITTA: ogni URI
 *    dentro la playlist (variant, EXT-X-MEDIA audio, EXT-X-KEY, EXT-X-MAP)
 *    diventa http://<ip>:<port>/c/<sid>/u/<b64url>;
 *  - GET /c/<sid>/u/<b64>   → fetch upstream (cookie di sessione + UA
 *    desktop + Range passthrough): se la risposta è un'altra playlist la
 *    riscrive a sua volta, altrimenti passa i byte (206/Content-Range
 *    preservati);
 *  - su OGNI risposta: Access-Control-Allow-Origin:* (DMR/CORS).
 *
 * Il telefono risolve i DNS via DoH ([LocalDohProxy.dns]) e manda i cookie
 * della WebView: il receiver non deve sapere NIENTE del sito.
 *
 * Ciclo di vita: start on demand alla prima proxied(); auto-stop dopo
 * [IDLE_STOP_MS] senza richieste (thread daemon). sid = token random per
 * sessione: senza, il telefono sarebbe un relay aperto sulla LAN.
 */
object CastMediaProxy {

    private const val TAG = "CastMediaProxy"
    private const val IDLE_STOP_MS = 15 * 60_000L
    private const val HEADER_LIMIT = 64 * 1024

    /** UA desktop: stesso fingerprint delle fetch di StreamResolver/download. */
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private class Session(val upstreamUrl: String, val referer: String, val createdAt: Long)

    private val sessions = ConcurrentHashMap<String, Session>()
    private val lastRequestAt = AtomicLong(0L)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var started = false
    @Volatile var port: Int = 0
        private set
    @Volatile private var lanIp: String = ""

    private val pool: ExecutorService by lazy {
        Executors.newCachedThreadPool { r ->
            Thread(r, "sctv-cast-proxy").apply { isDaemon = true }
        }
    }

    /** Client per le fetch upstream: DoH del telefono + cookie WebView + UA
     *  desktop. Timeout generosi (i segmenti possono essere lenti). */
    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(LocalDohProxy.dns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /** Ip LAN del telefono (IPv4 site-local su interfaccia wifi/eth, mai
     *  loopback): è l'indirizzo che il Chromecast deve raggiungere. */
    private fun findLanIp(): String {
        return runCatching {
            val candidates = mutableListOf<String>()
            val en = NetworkInterface.getNetworkInterfaces() ?: return@runCatching ""
            while (en.hasMoreElements()) {
                val ni = en.nextElement() as? NetworkInterface ?: continue
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                val name = ni.name ?: ""
                // Solo interfacce locali vere: wlan/eth (le rmnet/tun sono
                // cellulari/VPN — il Chromecast non le raggiungerebbe).
                if (!(name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("swlan"))) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val h = addr.hostAddress ?: continue
                        // site-local 192.168/10./172.16-31
                        if (h.startsWith("192.168.") || h.startsWith("10.") ||
                            h.startsWith("172.")
                        ) candidates.add(h)
                    }
                }
            }
            candidates.firstOrNull() ?: ""
        }.getOrDefault("")
    }

    /** Avvia il server se non attivo. false = impossibile (raro). */
    private fun start(): Boolean {
        if (started && serverSocket?.isClosed == false && lanIp.isNotBlank()) return true
        synchronized(this) {
            if (started && serverSocket?.isClosed == false && lanIp.isNotBlank()) return true
            runCatching {
                val ip = findLanIp()
                if (ip.isBlank()) {
                    Log.w(TAG, "nessun IP LAN trovato (wifi assente?)")
                    return false
                }
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(0))  // 0.0.0.0 — raggiungibile dal cast
                serverSocket = ss
                port = ss.localPort
                lanIp = ip
                started = true
                lastRequestAt.set(System.currentTimeMillis())
                Thread({ acceptLoop(ss) }, "sctv-cast-accept").apply {
                    isDaemon = true; start()
                }
                Thread({
                    // Watchdog idle: dopo IDLE_STOP_MS senza richieste si ferma.
                    while (started) {
                        Thread.sleep(60_000L)
                        if (System.currentTimeMillis() - lastRequestAt.get() > IDLE_STOP_MS) {
                            Log.i(TAG, "idle ${IDLE_STOP_MS / 60000}min → stop proxy cast")
                            stop()
                            break
                        }
                    }
                }, "sctv-cast-idle").apply { isDaemon = true; start() }
                Log.i(TAG, "cast proxy su $ip:$port")
                return true
            }.onFailure { Log.w(TAG, "avvio cast proxy fallito", it) }
            started = false
            return false
        }
    }

    fun stop() {
        synchronized(this) {
            started = false
            runCatching { serverSocket?.close() }
            serverSocket = null
            sessions.clear()
            Log.i(TAG, "cast proxy fermato")
        }
    }

    /**
     * URL da passare al receiver PER [upstreamUrl] (master HLS decorato con
     * token/h/lang). null = proxy non disponibile → il chiamante usa
     * l'URL diretto (fallback comportamento vecchio).
     */
    fun proxied(context: Context, upstreamUrl: String, referer: String): String? {
        if (upstreamUrl.isBlank()) return null
        if (!start()) return null
        val sid = newSessionId()
        sessions[sid] = Session(upstreamUrl, referer, System.currentTimeMillis())
        lastRequestAt.set(System.currentTimeMillis())
        val url = "http://$lanIp:$port/c/$sid/m"
        Log.i(TAG, "master servito via proxy: $url  (upstream=${upstreamUrl.substringBefore("token=")}…)")
        return url
    }

    private fun newSessionId(): String {
        val buf = ByteArray(10)
        java.security.SecureRandom().nextBytes(buf)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf)
    }

    // ------------------------------------------------------------ server loop

    private fun acceptLoop(ss: ServerSocket) {
        while (started && !ss.isClosed) {
            val client = try {
                ss.accept()
            } catch (t: Throwable) {
                break
            }
            try {
                pool.execute { handleClient(client) }
            } catch (t: Throwable) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 60_000
            client.tcpNoDelay = true
            val input = BufferedInputStream(client.getInputStream(), 32 * 1024)
            val header = readHeaderBlock(input) ?: return
            val lines = header.split("\r\n")
            val reqLine = lines.firstOrNull() ?: return
            val parts = reqLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1]
            lastRequestAt.set(System.currentTimeMillis())

            // CORS preflight (il receiver/DMR può farlo prima del GET).
            if (method == "OPTIONS") {
                writeResponse(client, 204, "No Content", mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Access-Control-Allow-Headers" to "Range,Origin,Accept",
                    "Access-Control-Allow-Methods" to "GET,OPTIONS",
                    "Access-Control-Max-Age" to "86400"
                ), null)
                return
            }
            if (method != "GET") {
                writeResponse(client, 405, "Method Not Allowed", corsHeaders(), null)
                return
            }
            val range = lines.firstOrNull {
                it.startsWith("Range:", ignoreCase = true)
            }?.substringAfter(':')?.trim()

            val m = Regex("^/c/([A-Za-z0-9_\\-]+)/(m|u)/(.+)$").find(path)
            val sid = m?.groupValues?.get(1)
            val kind = m?.groupValues?.get(2)
            val token = m?.groupValues?.get(3)
            val session = sid?.let { sessions[it] }
            if (session == null) {
                Log.w(TAG, "richiesta con sid sconosciuto: $path")
                writeResponse(client, 404, "Not Found", corsHeaders(), null)
                return
            }
            when (kind) {
                "m" -> servePlaylist(client, sid ?: "", session, session.upstreamUrl, range)
                "u" -> {
                    val upstream = decodeUpstreamUrl(token ?: "")
                    if (upstream == null) {
                        writeResponse(client, 400, "Bad Request", corsHeaders(), null)
                        return
                    }
                    serveUpstream(client, sid ?: "", session, upstream, range)
                }
                else -> writeResponse(client, 404, "Not Found", corsHeaders(), null)
            }
        } catch (t: Throwable) {
            Log.d(TAG, "connessione cast chiusa: ${t.message}")
        } finally {
            runCatching { client.close() }
        }
    }

    private fun decodeUpstreamUrl(token: String): String? {
        return runCatching {
            val decoded = String(
                Base64.getUrlDecoder().decode(
                    if (token.length % 4 == 2) token else token.padEnd(token.length + (4 - token.length % 4) % 4, '=')
                ), Charsets.UTF_8
            )
            // Solo http(s) — il proxy non è un relay generico.
            if (decoded.startsWith("https://") || decoded.startsWith("http://")) decoded else null
        }.getOrNull()
    }

    // ------------------------------------------------------------- upstream

    private fun fetchUpstream(session: Session, url: String, range: String?): okhttp3.Response? {
        return runCatching {
            val b = Request.Builder().url(url)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "*/*")
                .header("Referer", session.referer)
            runCatching { CookieManager.getInstance().getCookie(URI(url).host) }
                .getOrNull()?.takeIf { it.isNotBlank() }?.let { b.header("Cookie", it) }
            range?.takeIf { it.isNotBlank() }?.let { b.header("Range", it) }
            client.newCall(b.build()).execute()
        }.onFailure { Log.w(TAG, "upstream fetch failed $url: ${it.message}") }.getOrNull()
    }

    /** Serving di una playlist (master o variant): rewrite URI → proxy. */
    private fun servePlaylist(
        client: Socket,
        sid: String,
        session: Session,
        playlistUrl: String,
        range: String?
    ) {
        val resp = fetchUpstream(session, playlistUrl, range)
        if (resp == null || !resp.isSuccessful) {
            Log.w(TAG, "playlist non servibile HTTP ${resp?.code ?: -1}: $playlistUrl")
            writeResponse(client, 502, "Bad Gateway", corsHeaders(), null)
            resp?.close()
            return
        }
        resp.use { r ->
            val body = r.body?.bytes() ?: ByteArray(0)
            val rewritten = rewritePlaylist(String(body, Charsets.UTF_8), playlistUrl, sid)
            val out = rewritten.toByteArray(Charsets.UTF_8)
            writeResponse(
                client, 200, "OK",
                corsHeaders() + mapOf(
                    "Content-Type" to (r.header("Content-Type") ?: "application/vnd.apple.mpegurl"),
                    "Cache-Control" to "no-store"
                ),
                out.inputStream(), out.size.toLong()
            )
        }
    }

    /** Serving di segmento/chiave/init: pass-through dei byte (e degli header
     *  Range). Se è una m3u8 passante (master referenziata direttamente)
     *  la riscrive come le altre. */
    private fun serveUpstream(client: Socket, sid: String, session: Session, url: String, range: String?) {
        val resp = fetchUpstream(session, url, range) ?: run {
            writeResponse(client, 502, "Bad Gateway", corsHeaders(), null)
            return
        }
        resp.use { r ->
            val ctype = r.header("Content-Type") ?: ""
            if (ctype.contains("mpegurl") || url.substringBefore('?').endsWith(".m3u8")) {
                val body = r.body?.bytes() ?: ByteArray(0)
                val rewritten = rewritePlaylist(String(body, Charsets.UTF_8), url, sid)
                    .toByteArray(Charsets.UTF_8)
                writeResponse(
                    client, r.code, statusText(r.code),
                    corsHeaders() + mapOf(
                        "Content-Type" to (ctype.ifBlank { "application/vnd.apple.mpegurl" }),
                        "Cache-Control" to "no-store"
                    ),
                    rewritten.inputStream(), rewritten.size.toLong()
                )
                return
            }
            val headers = mutableMapOf<String, String>()
            for (name in listOf("Content-Type", "Content-Range", "Accept-Ranges")) {
                r.header(name)?.let { headers[name] = it }
            }
            if (headers["Content-Type"].isNullOrBlank()) {
                headers["Content-Type"] = "application/octet-stream"
            }
            headers.putAll(corsHeaders())
            val len = r.body?.contentLength() ?: -1L
            writeResponse(client, r.code, statusText(r.code), headers, r.body?.byteStream(), len)
            // NB: il body viene pumpato dentro writeResponse; la close di resp
            // (use) avviene dopo il pump perché writeResponse è sincrono.
        }
    }

    /** Riscrittura playlist: ogni URI (righe dirette, URI="...", EXT-X-MAP)
     *  diventa un URL del proxy STESSA sessione. I commenti senza URI
     *  restano invariati. */
    private fun rewritePlaylist(text: String, baseUrl: String, sid: String): String {
        val base = runCatching { URI(baseUrl) }.getOrNull() ?: return text
        return text.lineSequence().joinToString("\n") { raw ->
            val line = raw.trimEnd('\r')
            if (line.isBlank()) return@joinToString line
            if (line.startsWith("#")) {
                // Direttive con URI="..." — solo attribute URI, NON IV= (hex).
                val m = Regex("URI=\"([^\"]+)\"").find(line) ?: return@joinToString line
                val abs = resolveUri(base, m.groupValues[1]) ?: return@joinToString line
                line.replaceRange(m.range, "URI=\"${localUrl(abs, sid)}\"")
            } else {
                // Riga URI diretta (segmento / variante / chiave da playlist legacy)
                val abs = resolveUri(base, line) ?: return@joinToString line
                localUrl(abs, sid)
            }
        }
    }

    private fun resolveUri(base: URI, ref: String): String? {
        return runCatching {
            val abs = base.resolve(ref.trim())
            val s = abs.toString()
            if (s.startsWith("https://") || s.startsWith("http://")) s else null
        }.getOrNull()
    }

    private fun localUrl(absUrl: String, sid: String): String {
        val b64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(absUrl.toByteArray(Charsets.UTF_8))
        return "http://$lanIp:$port/c/$sid/u/$b64"
    }

    // ------------------------------------------------------------- response

    private fun corsHeaders(): Map<String, String> = mapOf(
        "Access-Control-Allow-Origin" to "*",
        "Access-Control-Expose-Headers" to "Content-Length,Content-Range"
    )

    private fun writeResponse(
        client: Socket,
        code: Int,
        text: String,
        headers: Map<String, String>,
        body: InputStream?,
        contentLength: Long = 0L
    ) {
        val out = client.getOutputStream()
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(text).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in headers) sb.append(k).append(": ").append(v).append("\r\n")
        when {
            body == null -> sb.append("Content-Length: 0\r\n")
            contentLength >= 0 -> sb.append("Content-Length: ").append(contentLength).append("\r\n")
            else -> sb.append("Transfer-Encoding: identity\r\n")  // close-delimited
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
        if (body != null) {
            val buf = ByteArray(32 * 1024)
            body.use { ins ->
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        206 -> "Partial Content"
        302 -> "Found"
        403 -> "Forbidden"
        404 -> "Not Found"
        416 -> "Range Not Satisfiable"
        502 -> "Bad Gateway"
        else -> "Status"
    }

    // ---------------------------------------------------------------- utils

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
}
