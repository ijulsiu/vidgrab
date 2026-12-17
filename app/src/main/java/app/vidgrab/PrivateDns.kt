package app.vidgrab

import android.content.Context
import android.util.Base64
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Private DNS for the app's browser and share panel: site names are looked up over encrypted DNS
 * (DNS-over-HTTPS) instead of the network's DNS. Web views can't take a DNS server, so they're pointed at a
 * small proxy inside the app that does the lookup and then passes the connection through untouched
 * (HTTPS stays end to end). Downloads themselves still use the phone's DNS.
 */
object PrivateDns {
    class Provider(val id: String, val label: String, val url: String)

    const val OFF = "off"
    const val CUSTOM = "custom"

    val PROVIDERS = listOf(
        Provider("cloudflare", "Cloudflare (1.1.1.1)", "https://cloudflare-dns.com/dns-query"),
        Provider("google", "Google (8.8.8.8)", "https://dns.google/dns-query"),
        Provider("quad9", "Quad9 (blocks harmful sites)", "https://dns.quad9.net/dns-query"),
        Provider("adguard", "AdGuard (blocks ads and trackers)", "https://dns.adguard-dns.com/dns-query"),
    )

    val supported: Boolean get() = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)

    /** The DNS-over-HTTPS address in use, or null when off. */
    fun endpoint(): String? = when (val id = Prefs.dns) {
        OFF -> null
        CUSTOM -> Prefs.dnsCustom.takeIf { it.startsWith("https://") }
        else -> PROVIDERS.firstOrNull { it.id == id }?.url
    }

    fun label(): String = when (val id = Prefs.dns) {
        OFF -> "Off"
        CUSTOM -> Prefs.dnsCustom.removePrefix("https://").substringBefore('/')
        else -> PROVIDERS.firstOrNull { it.id == id }?.label ?: "Off"
    }

    /**
     * Points the app's web views at the proxy (or back to direct) and calls [then] once that's in effect,
     * so the first page doesn't slip out before it.
     */
    fun apply(ctx: Context, then: () -> Unit) {
        val main = android.os.Handler(ctx.mainLooper)
        if (!supported) { then(); return }
        val ep = endpoint()
        val exec = java.util.concurrent.Executor { main.post(it) }
        if (ep == null) {
            LocalProxy.stop()
            ProxyController.getInstance().clearProxyOverride(exec) { then() }
            return
        }
        Resolver.endpoint = ep
        val port = LocalProxy.start()
        val config = ProxyConfig.Builder().addProxyRule("127.0.0.1:$port").build()
        ProxyController.getInstance().setProxyOverride(config, exec) { then() }
    }

    /** The provider picker, shared by Settings and the browser's menu. [changed] runs once the choice is in effect. */
    fun choose(act: android.app.Activity, changed: () -> Unit) {
        if (!supported) {
            android.app.AlertDialog.Builder(act).setTitle("Private DNS")
                .setMessage("This phone's Android System WebView is too old for this. Update it in the Play Store, then try again.")
                .setPositiveButton("OK", null).show()
            return
        }
        val ids = listOf(OFF) + PROVIDERS.map { it.id } + CUSTOM
        val labels = listOf("Off (use the network's DNS)") + PROVIDERS.map { it.label } + "Custom DNS-over-HTTPS address"
        var pick = ids.indexOf(Prefs.dns).coerceAtLeast(0)
        android.app.AlertDialog.Builder(act)
            .setTitle("Private DNS for Browse")
            .setSingleChoiceItems(labels.toTypedArray(), pick) { _, i -> pick = i }
            .setPositiveButton("Use") { _, _ ->
                if (ids[pick] == CUSTOM) askCustom(act, changed)
                else { Prefs.dns = ids[pick]; apply(act, changed) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun askCustom(act: android.app.Activity, changed: () -> Unit) {
        val field = android.widget.EditText(act).apply {
            hint = "https://dns.example.com/dns-query"
            setText(Prefs.dnsCustom)
            setSingleLine()
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val pad = (20 * act.resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(act).apply { setPadding(pad, pad / 2, pad, 0); addView(field) }
        android.app.AlertDialog.Builder(act)
            .setTitle("Custom DNS-over-HTTPS")
            .setMessage("The address your DNS provider gives for DNS-over-HTTPS. It starts with https://")
            .setView(box)
            .setPositiveButton("Use") { _, _ ->
                val v = field.text.toString().trim()
                if (!v.startsWith("https://") || v.length < 12) {
                    android.widget.Toast.makeText(act, "That isn't a DNS-over-HTTPS address. It has to start with https://", android.widget.Toast.LENGTH_LONG).show()
                } else {
                    Prefs.dnsCustom = v
                    Prefs.dns = CUSTOM
                    apply(act, changed)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /* ---------------------------- DNS messages ----------------------------- */

    /** RFC 1035 query for one name: recursion desired, one question. */
    fun query(name: String, type: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0))
        name.trimEnd('.').split('.').forEach { label ->
            val b = label.toByteArray(Charsets.US_ASCII)
            require(b.size in 1..63) { "Bad name: $name" }
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
        out.write(byteArrayOf(0, type.toByte(), 0, 1))
        return out.toByteArray()
    }

    class Answer(val addresses: List<ByteArray>, val ttl: Int)

    /** The A (4-byte) or AAAA (16-byte) addresses in a response, with the smallest TTL. */
    fun parse(msg: ByteArray, type: Int): Answer {
        fun u16(o: Int) = ((msg[o].toInt() and 0xff) shl 8) or (msg[o + 1].toInt() and 0xff)
        fun skipName(start: Int): Int {
            var o = start
            while (true) {
                val len = msg[o].toInt() and 0xff
                if (len == 0) return o + 1
                if (len and 0xC0 == 0xC0) return o + 2
                o += len + 1
            }
        }
        val rcode = msg[3].toInt() and 0x0f
        if (rcode != 0) return Answer(emptyList(), 0)
        val qd = u16(4)
        val an = u16(6)
        var o = 12
        repeat(qd) { o = skipName(o) + 4 }
        val out = ArrayList<ByteArray>()
        var ttl = Int.MAX_VALUE
        repeat(an) {
            o = skipName(o)
            val t = u16(o)
            val recordTtl = (u16(o + 4) shl 16) or u16(o + 6)
            val len = u16(o + 8)
            o += 10
            if (t == type && (len == 4 || len == 16)) {
                out += msg.copyOfRange(o, o + len)
                ttl = minOf(ttl, recordTtl)
            }
            o += len
        }
        return Answer(out, if (out.isEmpty()) 0 else ttl)
    }

    /* ------------------------------ resolver ------------------------------- */

    object Resolver {
        @Volatile var endpoint: String = PROVIDERS.first().url
        private class Entry(val addrs: List<InetAddress>, val until: Long)
        private val cache = ConcurrentHashMap<String, Entry>()

        fun resolve(host: String): List<InetAddress> {
            literal(host)?.let { return listOf(it) }
            val key = host.lowercase()
            cache[key]?.takeIf { it.until > System.currentTimeMillis() }?.let { return it.addrs }
            var a = lookup(key, 1)
            if (a.addresses.isEmpty()) a = lookup(key, 28)
            val addrs = a.addresses.map { InetAddress.getByAddress(key, it) }
            if (addrs.isEmpty()) throw java.net.UnknownHostException("$host: not found by ${endpoint.substringAfter("//").substringBefore('/')}")
            val ttl = a.ttl.coerceIn(60, 3600)
            cache[key] = Entry(addrs, System.currentTimeMillis() + ttl * 1000L)
            return addrs
        }

        private fun lookup(host: String, type: Int): Answer {
            val q = Base64.encodeToString(query(host, type), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val conn = URL("$endpoint?dns=$q").openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("Accept", "application/dns-message")
            try {
                if (conn.responseCode != 200) throw java.io.IOException("DNS server answered ${conn.responseCode}")
                return parse(conn.inputStream.use { it.readBytes() }, type)
            } finally {
                conn.disconnect()
            }
        }

        /** "93.184.216.34" or "[2001:db8::1]" are used as they are. */
        private fun literal(host: String): InetAddress? {
            val h = host.removePrefix("[").removeSuffix("]")
            val v4 = Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(h)
            return if (v4 || h.contains(':')) runCatching { InetAddress.getByName(h) }.getOrNull() else null
        }
    }

    /**
     * Asks for the first byte of [url] the way a web view would (through the proxy when Private DNS is on)
     * and says what came back, e.g. "HTTP 206, video/mp4, 2.1 MB" or "HTTP 403, text/html". For Debug info.
     */
    fun check(url: String, headers: Map<String, String>): String {
        val port = LocalProxy.port()
        val proxy = if (port != null) java.net.Proxy(java.net.Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port)) else java.net.Proxy.NO_PROXY
        val via = if (port != null) " (through Private DNS)" else ""
        return try {
            val c = URL(url).openConnection(proxy) as java.net.HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.setRequestProperty("Range", "bytes=0-0")
            val code = c.responseCode
            val type = c.contentType ?: "no type"
            val size = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()?.let { ", " + MediaUtil.sizeText(it) }.orEmpty()
            val moved = if (c.url.host != URL(url).host) ", from ${c.url.host}" else ""
            val says = if (code >= 400) runCatching {
                c.errorStream?.use { s -> val b = ByteArray(160); val n = s.read(b); if (n > 0) String(b, 0, n) else null }
            }.getOrNull()?.replace(Regex("<[^>]*>|\\s+"), " ")?.trim()?.take(80)?.let { ", says \"$it\"" }.orEmpty() else ""
            c.disconnect()
            "HTTP $code, $type$size$moved$says$via"
        } catch (e: Exception) {
            "failed$via: ${e.javaClass.simpleName} ${e.message.orEmpty().take(100)}"
        }
    }

    /* ------------------------------- proxy --------------------------------- */

    /** An HTTP proxy on 127.0.0.1 that resolves names with [Resolver], then relays bytes both ways. */
    object LocalProxy {
        private var server: ServerSocket? = null
        private val pool = Executors.newCachedThreadPool()

        @Synchronized
        fun start(): Int {
            server?.takeIf { !it.isClosed }?.let { return it.localPort }
            val s = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
            server = s
            Thread({
                while (!s.isClosed) {
                    val c = runCatching { s.accept() }.getOrNull() ?: break
                    pool.execute { runCatching { handle(c) }; runCatching { c.close() } }
                }
            }, "vidgrab-dns-proxy").apply { isDaemon = true }.start()
            return s.localPort
        }

        /** The port web views are sent to, or null while Private DNS is off. */
        fun port(): Int? = server?.takeIf { !it.isClosed }?.localPort

        /** Hosts whose connection already failed, logged once each so Debug info stays readable. */
        private val failedHosts = java.util.Collections.synchronizedSet(HashSet<String>())

        @Synchronized
        fun stop() {
            runCatching { server?.close() }
            server = null
        }

        private fun handle(client: Socket) {
            val input = BufferedInputStream(client.getInputStream())
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val parts = lines.first().split(' ')
            if (parts.size < 3) return
            val (method, target) = parts[0] to parts[1]
            val out = client.getOutputStream()
            if (method.equals("CONNECT", true)) {
                val host = target.substringBeforeLast(':').removePrefix("[").removeSuffix("]")
                val port = target.substringAfterLast(':').toIntOrNull() ?: 443
                val upstream = connect(host, port, out) ?: return
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
                out.flush()
                relay(client, input, out, upstream)
            } else {
                // Plain http://: forward the request in origin form, one request per connection.
                val url = runCatching { URL(target) }.getOrNull() ?: return badGateway(out, "Bad request")
                val upstream = connect(url.host, if (url.port > 0) url.port else 80, out) ?: return
                val path = (url.file.ifEmpty { "/" })
                val headers = lines.drop(1).filter {
                    it.isNotEmpty() && !it.startsWith("Proxy-", true) && !it.startsWith("Connection:", true)
                }
                val req = "$method $path ${parts[2]}\r\n" + headers.joinToString("") { "$it\r\n" } + "Connection: close\r\n\r\n"
                upstream.getOutputStream().write(req.toByteArray(Charsets.ISO_8859_1))
                relay(client, input, out, upstream)
            }
        }

        private fun connect(host: String, port: Int, out: OutputStream): Socket? {
            val addrs = runCatching { Resolver.resolve(host) }.getOrElse {
                DebugLog.log("Private DNS: ${it.message}")
                badGateway(out, "Private DNS couldn't find $host. ${it.message ?: ""}")
                return null
            }
            // IPv4 first: it works on more networks.
            for (a in addrs.sortedBy { if (it is Inet4Address) 0 else 1 }) {
                val s = Socket()
                if (runCatching { s.connect(InetSocketAddress(a, port), 10_000) }.isSuccess) return s
                runCatching { s.close() }
            }
            if (failedHosts.size < 20 && failedHosts.add(host)) {
                DebugLog.log("Private DNS: couldn't connect to $host:$port (tried ${addrs.joinToString { it.hostAddress ?: "?" }})")
            }
            badGateway(out, "Couldn't connect to $host")
            return null
        }

        private fun relay(client: Socket, fromClient: InputStream, toClient: OutputStream, upstream: Socket) {
            val up = pool.submit {
                runCatching { fromClient.copyTo(upstream.getOutputStream()) }
                runCatching { upstream.shutdownOutput() }
            }
            runCatching { upstream.getInputStream().copyTo(toClient) }
            runCatching { client.shutdownOutput() }
            runCatching { up.get(30, java.util.concurrent.TimeUnit.SECONDS) }
            runCatching { upstream.close() }
        }

        private fun badGateway(out: OutputStream, msg: String) {
            val body = msg.toByteArray()
            runCatching {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                out.write(body)
                out.flush()
            }
        }

        /** Request line and headers, up to the blank line. The body (if any) stays in [input]. */
        private fun readHead(input: InputStream): String? {
            val buf = ByteArrayOutputStream()
            var last4 = 0
            while (buf.size() < 64 * 1024) {
                val b = input.read()
                if (b < 0) return null
                buf.write(b)
                last4 = (last4 shl 8) or b
                if (last4 == 0x0D0A0D0A) return buf.toString("ISO-8859-1").trimEnd()
            }
            return null
        }
    }
}
