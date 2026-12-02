package com.frpdock.core

import android.util.Log
import com.frpdock.core.cert.CertStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager

/**
 * 本地 TLS 终结器（设计稿 §9「方案 B」的 TCP 变体）。
 *
 * 为什么需要它：`type = "tcp"` 的 frp 代理是裸字节转发，TLS 必须由某一端终结。
 * 第三方 frps（ChmlFrp / frp-box 之类）只给一个 TCP remotePort，没有 vhostHTTPSPort，
 * 所以 `https2http` 插件（方案 A）用不了。正确做法是在手机上把 TLS 收掉：
 *
 *   公网 ──TLS──► frps:remotePort ──tcp──► 本进程(127.0.0.1:listenPort)
 *        ──明文 h1──► 127.0.0.1:upstreamPort（你真正的本地服务）
 *
 * 证书全程留在手机上，frps 只搬字节。
 *
 * 取舍（照设计稿）：
 * - ALPN 只声明 http/1.1。声明 h2 会让 Chrome 先发 `PRI * HTTP/2.0` 前言，我们没有 h2 实现，
 *   只能回 400 →「所有请求都失败」，比慢更糟。
 * - blocking IO + 线程池，不上 NIO：256 并发对个人服务远超需求，NIO 状态机 + TLS 交互
 *   会引入大量边界 bug，线程模型还能用 thread dump 直接看。
 * - 不发 HSTS：它不区分端口，一旦开了，同域名其它 http 端口会被强制升级，全挂。
 */
class TlsTerminator(
    private val tag: String,
    private val listenPort: Int,
    private val upstreamIp: String,
    private val upstreamPort: Int,
    private val certId: String,
    private val onLog: (String) -> Unit,
) : Closeable {

    companion object {
        private const val MAX_CONCURRENT = 64
        private const val HANDSHAKE_TIMEOUT = 10_000
        private const val HEADER_TIMEOUT = 15_000
        private const val UPSTREAM_CONNECT_TIMEOUT = 3_000
        private const val UPSTREAM_READ_TIMEOUT = 60_000
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_HEADERS = 100
        private const val BUF = 16 * 1024
        private const val MAX_BODY_BYTES = 32L * 1024 * 1024
        /** 单个请求的墙钟上限：soTimeout 是逐次 read 的超时，挡不住慢速注入。 */
        private const val REQUEST_DEADLINE_MS = 30_000L
        /** WebSocket 单独限流：WS 连接会独占线程直到断开，不限会把普通 HTTPS 的 permit 吃光。 */
        private const val MAX_WEBSOCKETS = 16
        /** 隧道内（WS）两方向都没有数据的最长时间。 */
        private const val TUNNEL_IDLE_MS = 300_000L
    }

    private val running = AtomicBoolean(false)
    private val permits = Semaphore(MAX_CONCURRENT)
    private var server: SSLServerSocket? = null
    private var acceptor: Thread? = null
    private val pool = Executors.newFixedThreadPool(MAX_CONCURRENT)
    private val active = HashSet<Socket>()
    // removeOnCancel：默认实现会把已取消的 watchdog 留在队列里 30s，keep-alive 高频请求下堆积。
    private val killer = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "tls-kill-$listenPort").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true; setRemoveOnCancelPolicyCompat() }
    private val wsPermits = Semaphore(MAX_WEBSOCKETS)

    @Volatile
    var bound = false
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun start(): Boolean {
        if (running.get()) return true
        val material = CertStore.load(certId)
        if (material == null) {
            lastError = "证书 $certId 解不开（可能已被删除）"
            onLog("[tls] $lastError")
            return false
        }
        val ctx = runCatching { buildContext(material) }.getOrElse {
            lastError = "SSLContext 初始化失败：${it.message}"
            onLog("[tls] $lastError")
            return false
        }
        val ss = runCatching {
            (ctx.serverSocketFactory.createServerSocket(
                listenPort, 50, InetAddress.getByName("127.0.0.1")
            ) as SSLServerSocket)
        }.getOrElse {
            lastError = "端口 $listenPort 无法监听：${it.message}"
            onLog("[tls] $lastError")
            return false
        }
        ss.needClientAuth = false
        ss.sslParameters = SSLParameters().apply { applicationProtocols = arrayOf("http/1.1") }
        server = ss
        running.set(true)
        bound = true
        lastError = null
        onLog("[tls] 监听 127.0.0.1:$listenPort → $upstreamIp:$upstreamPort（证书 $certId）")

        acceptor = Thread({
            Log.i(tag, "[tls] accept 线程启动 port=" + listenPort)
            while (running.get()) {
                val s = try {
                    ss.accept() as SSLSocket
                } catch (e: Exception) {
                    if (running.get()) Log.w(tag, "[tls] accept 失败：${e.message}")
                    continue
                }
                Log.i(tag, "[tls] accepted " + s.remoteSocketAddress + " port=" + listenPort)
                if (!permits.tryAcquire()) {
                    runCatching { s.close() }
                    onLog("[tls] 并发已满（$MAX_CONCURRENT），已断开新连接")
                    continue
                }
                synchronized(active) { active.add(s) }
                try {
                    pool.execute {
                        try {
                            serve(s)
                        } catch (e: Throwable) {
                            Log.w(tag, "[tls] 连接异常：${e.javaClass.simpleName}: ${e.message}")
                        } finally {
                            synchronized(active) { active.remove(s) }
                            runCatching { s.close() }
                            permits.release()
                        }
                    }
                } catch (e: RejectedExecutionException) {
                    // close() 之后 acceptor 竞态抢到一条连接：不处理就会漏 socket 与 permit。
                    synchronized(active) { active.remove(s) }
                    runCatching { s.close() }
                    permits.release()
                }
            }
        }, "tls-$listenPort").apply { isDaemon = true; start() }
        return true
    }

    override fun close() {
        running.set(false)
        bound = false
        runCatching { server?.close() }
        server = null
        acceptor?.interrupt()
        acceptor = null
        // 已建立的连接不受 server.close() 影响；不主动关就会一直跑到超时，且继续占着 permit。
        synchronized(active) {
            active.forEach { runCatching { it.close() } }
            active.clear()
        }
        // 池里的线程是非守护线程，不 shutdown 就永久存活（每次重启泄漏一批）
        runCatching { pool.shutdownNow() }
        runCatching { killer.shutdownNow() }
    }

    /** ScheduledThreadPoolExecutor.removeOnCancel 在 API 21+ 就有，这里只是把调用收口。 */
    private fun ScheduledThreadPoolExecutor.setRemoveOnCancelPolicyCompat() { removeOnCancelPolicy = true }

    // ------------------------------------------------------------------ 单连接

    private fun serve(s: SSLSocket) {
        Log.i(tag, "[tls] serve 开始 " + s.remoteSocketAddress)
        s.tcpNoDelay = true
        Log.i(tag, "[tls] soTimeout 前")
        s.soTimeout = HANDSHAKE_TIMEOUT
        Log.i(tag, "[tls] 开始握手 soTimeout=" + s.soTimeout + " enabled=" + s.enabledProtocols?.joinToString())
        try {
            s.startHandshake()
            Log.i(tag, "[tls] 握手完成协议=" + s.session?.protocol + " 套件=" + s.session?.cipherSuite)
        } catch (e: Exception) {
            Log.i(tag, "[tls] 握手异常 " + e.javaClass.name + " " + e.message)
            Log.w(tag, "[tls] 握手失败：${e.javaClass.simpleName}: ${e.message}")
            return
        }
        s.soTimeout = HEADER_TIMEOUT
        val cin = BufferedInputStream(s.inputStream, BUF)
        val cout = BufferedOutputStream(s.outputStream, BUF)
        var alive = true
        while (alive && running.get()) {
            // 硬截止：到点直接关 socket，把一字节一停的慢速连接赶走。
            // soTimeout 是"每次 read"超时，单独用它可以被拖上几天。
            val watchdog = try {
                killer.schedule({ runCatching { s.close() } }, REQUEST_DEADLINE_MS, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                null
            }
            alive = try {
                when (val r = handleOne(cin, cout, System.currentTimeMillis())) {
                    HandleResult.KeepAlive -> true
                    HandleResult.Close -> false
                    is HandleResult.Tunnel -> {
                        // 隧道连接不受 30s 请求墙钟限制；先撤 watchdog 再进泵。
                        runCatching { watchdog?.cancel(false) }
                        s.soTimeout = 0
                        wsTunnel(cin, cout, r.up)
                        false
                    }
                }
            } finally {
                runCatching { watchdog?.cancel(false) }
            }
        }
    }

    private sealed class HandleResult {
        object KeepAlive : HandleResult()
        object Close : HandleResult()
        class Tunnel(val up: Socket) : HandleResult()
    }

    /** handleOne 判定要走 WS 隧道时把已握手的上游 socket 放在这里，serve 取走。 */
    private val tunnelSocket = java.util.concurrent.atomic.AtomicReference<Socket?>()

    /** @return KeepAlive / Close / Tunnel（上游已返回 101，socket 由 Tunnel 携带）。 */
    private fun handleOne(cin: InputStream, cout: OutputStream, startedAt: Long): HandleResult {
        Log.i(tag, "[tls] 等请求头…")
        val head = readHead(cin) ?: run { Log.i(tag, "[tls] 请求头读不到（对端关闭）"); return HandleResult.Close }
        // 只按 CRLF 切行；任何残留的裸 LF/CR/NUL 说明对端在用畸形写法绕过按行解析。
        if (hasBareControl(head)) {
            writeSimple(cout, 400, "Bad Request", "请求头含裸控制字符")
            return HandleResult.Close
        }
        val lines = head.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return HandleResult.Close
        if (!headersWellFormed(lines)) {
            writeSimple(cout, 400, "Bad Request", "请求头格式不合规")
            return HandleResult.Close
        }
        val reqLine = lines[0]
        val parts = reqLine.split(' ')
        if (parts.size < 3) {
            writeSimple(cout, 400, "Bad Request", "请求行不完整")
            return HandleResult.Close
        }
        val version = parts[2]
        val headMethod = parts[0]
        // 只接受 origin-form：绝对 URI 会被上游按代理语义解析，version 也要白名单。
        if (!version.equals("HTTP/1.1", true) && !version.equals("HTTP/1.0", true)) {
            writeSimple(cout, 400, "Bad Request", "不支持的 HTTP 版本")
            return HandleResult.Close
        }
        if (!parts[1].startsWith("/") && parts[1] != "*") {
            writeSimple(cout, 400, "Bad Request", "只接受 origin-form 请求目标")
            return HandleResult.Close
        }
        val headers = parseHeaders(lines)
        val hGet = { n: String -> headers.entries.firstOrNull { it.key.equals(n, true) }?.value?.firstOrNull() }

        val connection = hGet("Connection") ?: ""
        val upgrade = hGet("Upgrade") ?: ""
        val clientKeepAlive = version.equals("HTTP/1.1", true) && !connection.contains("close", true)

        val bodyLen = hGet("Content-Length")?.toLongOrNull()
        val chunkedReq = hGet("Transfer-Encoding")?.contains("chunked", true) == true

        // 同时存在 CL 与 TE 是经典请求走私前置条件：本进程按 CL 读、上游按 TE 读，
        // 对同一段字节的边界理解不一致，剩余字节会被上游当成第二个请求。直接拒绝。
        val clValues = headers.entries.firstOrNull { it.key.equals("Content-Length", true) }?.value?.distinct()
        if (clValues != null && clValues.size > 1) {
            writeSimple(cout, 400, "Bad Request", "多个不一致的 Content-Length")
            return HandleResult.Close
        }
        if (hGet("Content-Length") != null && hGet("Transfer-Encoding") != null) {
            writeSimple(cout, 400, "Bad Request", "同时带 Content-Length 与 Transfer-Encoding")
            return HandleResult.Close
        }
        if (bodyLen != null && bodyLen > MAX_BODY_BYTES) {
            writeSimple(cout, 413, "Payload Too Large", "请求体超过上限")
            return HandleResult.Close
        }

        // WebSocket：只认真握手（GET + Sec-WebSocket-Key 是 16 字节 base64 + Version 13 + 无 body）。
        // 之前只看 Upgrade/Connection 两个头就走隧道，且用客户端**原始**请求头字节直写上游：
        // X-Forwarded-* 剥离、长度头重建全部失效，两个头就能把终结器变成无过滤的 TCP 隧道。
        val isWsHandshake = headMethod.equals("GET", true) &&
            upgrade.equals("websocket", true) && connection.contains("upgrade", true) &&
            hGet("Sec-WebSocket-Version")?.trim() == "13" &&
            (hGet("Sec-WebSocket-Key")?.let { runCatching { android.util.Base64.decode(it.trim(), android.util.Base64.DEFAULT).size == 16 }.getOrDefault(false) } ?: false) &&
            bodyLen == null && !chunkedReq
        // 请求行可能带 ?token=… 之类的敏感 query，不进 logcat。
        Log.i(tag, "[tls] 请求 " + headMethod + " " + parts[1].substringBefore('?') + " bodyLen=" + bodyLen)
        val up = try {
            Socket().apply {
                connect(java.net.InetSocketAddress(upstreamIp, upstreamPort), UPSTREAM_CONNECT_TIMEOUT)
                soTimeout = UPSTREAM_READ_TIMEOUT
                tcpNoDelay = true
            }
        } catch (e: Exception) {
            Log.w(tag, "[tls] 上游 $upstreamIp:$upstreamPort 连不上（cert $certId）")
            writeSimple(cout, 502, "Bad Gateway", "本地服务未监听")
            return HandleResult.Close
        }

        var handedOver = false
        var keepAliveOut = false
        // 不能用 up.use {}：握手路径 return 时 use 会先关掉 socket，隧道刚建立就断。
        try {
            val uin = BufferedInputStream(up.getInputStream(), BUF)
            val uout = BufferedOutputStream(up.getOutputStream(), BUF)

            val sb = StringBuilder()
            sb.append(reqLine).append("\r\n")
            val connTokens = (hGet("Connection") ?: "").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            for ((k, vs) in headers) {
                val lk = k.lowercase()
                // WS 握手例外：Connection: Upgrade / Upgrade: websocket 必须原样到上游，否则上游按普通 GET 处理。
                if (isWsHandshake && (lk == "connection" || lk == "upgrade")) {
                    for (v in vs) sb.append(k).append(": ").append(v).append("\r\n")
                    continue
                }
                if (isHopByHop(lk) || lk in connTokens) continue
                // 只有一条长度声明时才转发长度头；多条（含重复）一律由本进程按实际行为重写，
                // 避免"终结器读 N 字节、上游读 M 字节"的分歧。
                if (lk == "content-length" || lk == "transfer-encoding" || lk == "expect") continue
                // 回环信任边界：客户端的来源头一律丢弃，防止伪造 127.0.0.1 冒充本机。
                if (lk == "x-forwarded-for" || lk == "x-real-ip" || lk == "forwarded" ||
                    lk == "x-forwarded-proto" || lk == "x-forwarded-host"
                ) continue
                for (v in vs) sb.append(k).append(": ").append(v).append("\r\n")
            }
            if (chunkedReq) sb.append("Transfer-Encoding: chunked\r\n")
            else if (bodyLen != null) sb.append("Content-Length: ").append(bodyLen).append("\r\n")
            sb.append("\r\n")
            uout.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            if (isWsHandshake) {
                // 握手头已按同一套规则过滤后发出；只有上游真的回 101 才进隧道，否则按普通响应处理。
                uout.flush()
                val r = handleWsResponse(cin, cout, up, clientKeepAlive)
                if (r is HandleResult.Tunnel) handedOver = true
                return r
            }
            // Expect: 100-continue：客户端在等 100 才发 body，我们却在等 body 才读上游 → 死锁到 30s watchdog。
            // 转发时已剥掉 Expect（上游不会再发 100），这里代答一个 100 让客户端把 body 发出来。
            if (hGet("Expect")?.contains("100-continue", true) == true) {
                cout.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                cout.flush()
            }
            val reqBodyOk = when {
                bodyLen != null && bodyLen > 0 -> copyExactly(cin, uout, bodyLen)
                chunkedReq -> copyChunked(cin, uout)
                else -> true
            }
            uout.flush()
            if (!reqBodyOk) {
                Log.w(tag, "[tls] 请求体不完整，关闭连接（cert $certId）")
                return HandleResult.Close
            }

            Log.i(tag, "[tls] 已转发到上游，等响应头…")
            var respHead = readHead(uin)
            if (respHead == null) {
                Log.w(tag, "[tls] 上游没有返回响应头（cert $certId）")
                writeSimple(cout, 504, "Gateway Timeout", "本地服务无响应")
                return HandleResult.Close
            }
            // 上游 100/103 等 informational 不是最终响应：原样转发（不加 Connection），继续读下一段头。
            // 之前把它当完整响应，真正的 200 被丢掉，客户端挂到 30s watchdog。
            while (respHead != null && isInformational(respHead!!)) {
                val rh = respHead!!
                if (hasBareControl(rh)) { writeSimple(cout, 502, "Bad Gateway", "上游响应头异常"); return HandleResult.Close }
                cout.write((rh + "\r\n").toByteArray(Charsets.ISO_8859_1))
                cout.flush()
                respHead = readHead(uin) ?: run { writeSimple(cout, 504, "Gateway Timeout", "本地服务无响应"); return HandleResult.Close }
            }
            val finalRespHead: String = respHead ?: run { writeSimple(cout, 504, "Gateway Timeout", "本地服务无响应"); return HandleResult.Close }
            if (hasBareControl(finalRespHead)) {
            writeSimple(cout, 502, "Bad Gateway", "上游响应头异常")
            return HandleResult.Close
        }
        val rlines = finalRespHead.split("\r\n").filter { it.isNotEmpty() }
            val statusLine = rlines.firstOrNull() ?: "HTTP/1.1 502 Bad Gateway"
            val statusCode = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            val rheaders = parseHeaders(rlines)
            val rget = { n: String -> rheaders.entries.firstOrNull { it.key.equals(n, true) }?.value?.firstOrNull() }
            val rLen = rget("Content-Length")?.toLongOrNull()
            val rChunked = rget("Transfer-Encoding")?.contains("chunked", true) == true

            val rb = StringBuilder()
            rb.append(statusLine).append("\r\n")
            val rConnTokens = (rget("Connection") ?: "").split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            for ((k, vs) in rheaders) {
                val lk = k.lowercase()
                if (isHopByHop(lk) || lk in rConnTokens) continue
                for (v in vs) rb.append(k).append(": ").append(v).append("\r\n")
            }
            // 无长度声明的响应只能用"上游关连接"界定 body，那这条连接就不能再复用，
            // 否则客户端把后续响应当成上一个 body。HEAD / 1xx / 204 / 304 本来就不带 body。
            val noBody = headMethod.equals("HEAD", true) || statusCode == 204 || statusCode == 304 || statusCode in 100..199
            val eofBounded = !noBody && !rChunked && rLen == null
            val keepAlive = clientKeepAlive && !eofBounded
            keepAliveOut = keepAlive
            rb.append(if (keepAlive) "Connection: keep-alive\r\n" else "Connection: close\r\n")
            rb.append("\r\n")
            cout.write(rb.toString().toByteArray(Charsets.ISO_8859_1))
            cout.flush()

            when {
                noBody -> Unit
                rChunked -> if (!copyChunked(uin, cout)) return HandleResult.Close
                rLen != null && rLen > 0 -> if (!copyExactly(uin, cout, rLen)) return HandleResult.Close
                rLen != null -> Unit
                else -> { copyUntilEof(uin, cout); return HandleResult.Close }
            }
            cout.flush()
        } finally {
            // 只有没移交所有权（非隧道）才关；隧道由 wsTunnel 自己 up.use 关
            if (!handedOver) runCatching { up.close() }
        }
        return if (keepAliveOut) HandleResult.KeepAlive else HandleResult.Close
    }

    private val headerNameRe = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")

    /** 解析后的头名/头值是否合规（RFC 7230 token + field-value）。不合规直接 400，不靠 trim 修正：
     *  `X-Forwarded-For\x0b` 这种带 VT 的名字不会被精确匹配的剥离规则命中，却会被宽松上游当同名头。 */
    private fun headersWellFormed(lines: List<String>): Boolean {
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx <= 0) return false
            val name = lines[i].substring(0, idx)
            val value = lines[i].substring(idx + 1)
            if (!headerNameRe.matches(name)) return false
            if (value.any { (it.code < 0x20 && it != '\t') || it.code == 0x7F }) return false
            if (value.startsWith(" ") || value.startsWith("\t")) continue // 合法 OWS
        }
        return true
    }

    private fun respCode(head: String?): Int = head?.substringBefore("\r\n")?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
    private fun isInformational(head: String): Boolean = respCode(head).let { it in 100..199 }

    private fun parseHeaders(lines: List<String>): LinkedHashMap<String, MutableList<String>> {
        val h = LinkedHashMap<String, MutableList<String>>()
        for (i in 1 until lines.size) {
            val idx = lines[i].indexOf(':')
            if (idx <= 0) continue
            h.getOrPut(lines[i].substring(0, idx)) { ArrayList() }
                .add(lines[i].substring(idx + 1).trim())
        }
        return h
    }

    /** WS 握手头已发给上游：读上游首个响应，101 → 把 socket 交给 serve 走隧道；否则按普通响应回给客户端。 */
    private fun handleWsResponse(cin: InputStream, cout: OutputStream, up: Socket, clientKeepAlive: Boolean): HandleResult {
        if (!wsPermits.tryAcquire()) {
            runCatching { up.close() }
            writeSimple(cout, 503, "Service Unavailable", "WebSocket 并发已满")
            return HandleResult.Close
        }
        val uin = BufferedInputStream(up.getInputStream(), BUF)
        var respHead = readHead(uin)
        var code = respCode(respHead)
        // 101 也是 1xx：握手路径只跳过 100/102/103 这类前置信息响应，101 本身就是目标，必须停下
        while (respHead != null && code in 100..199 && code != 101) {
            cout.write((respHead + "\r\n").toByteArray(Charsets.ISO_8859_1)); cout.flush()
            respHead = readHead(uin)
            code = respCode(respHead)
        }
        if (respHead == null || code != 101) {
            wsPermits.release()
            runCatching { up.close() }
            writeSimple(cout, 502, "Bad Gateway", "上游未接受 WebSocket 升级")
            return HandleResult.Close
        }
        cout.write((respHead + "\r\n").toByteArray(Charsets.ISO_8859_1))
        cout.flush()
        Log.i(tag, "[tls] WebSocket 握手完成，进入隧道")
        return HandleResult.Tunnel(up)
    }

    private fun wsTunnel(cin: InputStream, cout: OutputStream, up: Socket) {
        try {
            up.use {
                val uin = it.getInputStream()
                val uout = BufferedOutputStream(it.getOutputStream(), BUF)
                val closed = AtomicBoolean(false)
                val lastIo = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
                val idleWatcher = Thread {
                    while (!closed.get() && running.get()) {
                        Thread.sleep(5000)
                        if (System.currentTimeMillis() - lastIo.get() > TUNNEL_IDLE_MS) {
                            Log.i(tag, "[tls] WebSocket 空闲超过 300s，断开")
                            closed.set(true)
                            runCatching { up.close() }; runCatching { cout.close() }
                            break
                        }
                    }
                }
                val up1 = Thread {
                    runCatching {
                        val buf = ByteArray(BUF)
                        while (!closed.get() && running.get()) {
                            val n = uin.read(buf)
                            if (n < 0) {
                                // 上游关了：客户端这一侧也要收尾，否则"客户端不发、上游已关"会挂到空闲超时
                                runCatching { cout.close() }
                                break
                            }
                            lastIo.set(System.currentTimeMillis())
                            cout.write(buf, 0, n); cout.flush()
                        }
                    }.onFailure { closed.set(true) }
                }
                val up2 = Thread {
                    runCatching {
                        val buf = ByteArray(BUF)
                        while (!closed.get() && running.get()) {
                            val n = cin.read(buf)
                            if (n < 0) { runCatching { it.shutdownOutput() }; break }
                            lastIo.set(System.currentTimeMillis())
                            uout.write(buf, 0, n); uout.flush()
                        }
                    }.onFailure { closed.set(true) }
                }
                Log.i(tag, "[tls] wsTunnel 泵启动")
                idleWatcher.isDaemon = true; up1.isDaemon = true; up2.isDaemon = true
                idleWatcher.start(); up1.start(); up2.start()
                up1.join(); up2.join()
                closed.set(true)
            }
        } finally {
            wsPermits.release()
        }
    }

    // ------------------------------------------------------------------ 工具

/**
     * 头部是否含"裸"控制字符。
     *
     * 只允许 CRLF 成对出现：单独的 \r 或单独的 \n 会让上游按换行重新切分头部，
     * 从而绕过 TE/CL 检查（请求走私）。注意不能简单判断"含 \r 就拒绝"——
     * 合法的头部行结尾本来就是 \r\n。
     */
    private fun hasBareControl(head: String): Boolean {
        for (i in head.indices) {
            when (head[i]) {
                '\r' -> if (i + 1 >= head.length || head[i + 1] != '\n') return true
                '\n' -> if (i == 0 || head[i - 1] != '\r') return true
                '\u0000' -> return true
            }
        }
        return false
    }

    private fun readHead(inp: InputStream): String? {
        val sb = StringBuilder()
        var total = 0
        var nl = 0
        while (true) {
            val b = try {
                inp.read()
            } catch (e: SocketTimeoutException) {
                return null
            }
            if (b < 0) {
                // 对端在头没结束时关闭：有内容就交给上层按残缺头处理。
                val cut = sb.toString().removeSuffix("\r\n\r\n")
                return if (cut.isBlank()) null else cut
            }
            total++
            if (total > MAX_HEADER_BYTES) return null
            sb.append(b.toChar())
            if (b == '\n'.code) {
                nl++
                if (nl > MAX_HEADERS) return null
            }
            // 头结束标记是 CRLFCRLF（4 字节）。
            // 早期版本误判成 "\n\n"，导致永远读不到结束、只能等对端关闭才返回（实测卡 8 秒）。
            val n = sb.length
            if (n >= 4 && sb[n - 4] == '\r' && sb[n - 3] == '\n' &&
                sb[n - 2] == '\r' && sb[n - 1] == '\n'
            ) {
                return sb.substring(0, n - 4)
            }
        }
    }

    private fun writeSimple(out: OutputStream, code: Int, reason: String, detail: String) {
        val body = "<h1>$code $reason</h1><p>$detail</p>"
        val bytes = body.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            out.write(resp.toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        }
    }

    private fun isHopByHop(name: String): Boolean = when (name.lowercase()) {
        "connection", "keep-alive", "proxy-connection", "proxy-authenticate",
        "proxy-authorization", "te", "trailer", "upgrade" -> true
        else -> false
    }

    /** @return 是否完整复制了 n 字节；false 表示帧不完整，连接不可复用。 */
    private fun copyExactly(inp: InputStream, out: OutputStream, n: Long): Boolean {
        var left = n
        val buf = ByteArray(BUF)
        while (left > 0) {
            val want = minOf(buf.size.toLong(), left).toInt()
            val r = inp.read(buf, 0, want)
            if (r < 0) return false
            out.write(buf, 0, r)
            left -= r
        }
        out.flush()
        return true
    }

    private fun copyUntilEof(inp: InputStream, out: OutputStream) {
        val buf = ByteArray(BUF)
        while (true) {
            val r = inp.read(buf)
            if (r < 0) break
            out.write(buf, 0, r)
            out.flush()
        }
    }

    /**
     * chunked 原样搬运：不改分块大小、不改 trailer。
     *
     * @return 是否读到完整的 0 块；false 表示分块帧损坏（超大/负数/截断），连接必须关闭，
     *   否则残余字节会被当成下一个请求解析（自造走私）。
     */
    private fun copyChunked(inp: InputStream, out: OutputStream): Boolean {
        while (true) {
            val line = readLine(inp) ?: return false
            out.write(line.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            // 用无符号解析，避免 "FFFFFFFF" 变 null、"-1" 变负值绕过判断
            val size = line.trim().substringBefore(';').trim().toLongOrNull(16) ?: return false
            if (size < 0 || size > MAX_BODY_BYTES) return false
            if (size == 0L) {
                var trailerBytes = 0
                while (true) {
                    val t = readLine(inp) ?: return false
                    trailerBytes += t.length
                    if (trailerBytes > 8 * 1024) return false
                    out.write(t.toByteArray(Charsets.ISO_8859_1))
                    if (t == "\r\n" || t == "\n") break
                }
                out.flush()
                return true
            }
            if (!copyExactly(inp, out, size)) return false
            val crlf = ByteArray(2)
            var got = 0
            while (got < 2) {
                val r = inp.read(crlf, got, 2 - got)
                if (r < 0) return false
                got += r
            }
            out.write(crlf)
            out.flush()
        }
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = inp.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            sb.append(b.toChar())
            if (b == '\n'.code) return sb.toString()
            if (sb.length > 8192) return null
        }
    }

    private fun buildContext(m: CertStore.Material): SSLContext {
        val km = SingleCertKeyManager(m.key, m.chain.toTypedArray())
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(arrayOf<KeyManager>(km), null, SecureRandom())
        return ctx
    }
}

/**
 * 单证书 KeyManager。必须继承 X509ExtendedKeyManager：
 * SSLEngine 路径只调 chooseEngineServerAlias，只实现 chooseServerAlias 会拿到 null，
 * 握手报 "no cipher suites in common"，错误完全不指向根因。
 */
private class SingleCertKeyManager(
    private val key: PrivateKey,
    private val chain: Array<X509Certificate>,
) : X509ExtendedKeyManager() {

    private val alias = "frpdock"

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
        arrayOf(alias)

    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String = alias

    override fun chooseEngineServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        engine: javax.net.ssl.SSLEngine?,
    ): String = alias

    override fun getCertificateChain(a: String?): Array<X509Certificate> = chain

    override fun getPrivateKey(a: String?): PrivateKey = key

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: Socket?,
    ): String? = null
}