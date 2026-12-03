package com.LayarKacaProvider

import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

// ============================================================================
// HYDRAX / ABYSS (abyssplayer.com, abyss.to)
//
// Alur yang sudah diverifikasi langsung ke server (bukan tebakan):
//   1. GET https://abyssplayer.com/<slug>  -> berisi  const datas = "<base64>"
//   2. base64 -> bytes -> dibaca sebagai Latin-1 -> JSON {slug, md5_id, user_id, media}
//   3. key  = MD5("<user_id>:<slug>:<md5_id>") dalam bentuk HEX (32 karakter ASCII)
//      iv   = key[0..15]
//      media didekripsi dengan AES-256-CTR memakai (key, iv) di atas
//   4. hasilnya JSON {mp4:{sources:[{label,size,path,url,partSize}], domains, fristDatas}}
//   5. URL video = sources[].url + "/" + sources[].path
//   6. Header wajib saat mengambil video: Referer: https://abyssplayer.com/ + UA mobile Chrome
//
// CATATAN PENTING soal isi file video (juga sudah diverifikasi, bukan asumsi):
//   - Hanya 64 KiB (65536 byte) PERTAMA yang terenkripsi. Sisanya plaintext MP4.
//   - Kunci file bukan dari path lengkap, tapi dari NAMA FILE saja (basename):
//        key = MD5(basename) hex ASCII, iv = key[0..15], AES-256-CTR,
//        counter bersifat ABSOLUT: counter = iv + (offset / 16)
//   - Karena itu video TIDAK bisa diputar langsung oleh ExoPlayer; byte 0..65535
//     harus didekripsi dulu saat streaming. Itulah fungsi AbyssProxy di bawah.
// ============================================================================

private const val ABYSS_TAG = "Abyss"
private const val ABYSS_UA =
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
private const val ABYSS_REFERER = "https://abyssplayer.com/"

/** Jumlah byte awal file video yang terenkripsi. Terverifikasi: 65536. */
private const val ABYSS_ENCRYPTED_HEAD = 65536

// ============================================================================
// CRYPTO
// ============================================================================
internal object AbyssCrypto {

    /** MD5 dalam bentuk hex huruf kecil (32 karakter). */
    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            if (v < 16) sb.append('0')
            sb.append(Integer.toHexString(v))
        }
        return sb.toString()
    }

    /**
     * Meniru `charCodeAt(i) & 0xFF` milik JavaScript.
     * Dipakai untuk mengubah String (hasil parse JSON Latin-1) kembali menjadi byte.
     */
    fun latin1Bytes(s: String): ByteArray {
        val out = ByteArray(s.length)
        for (i in s.indices) out[i] = s[i].code.toByte()
        return out
    }

    /**
     * AES-CTR memakai mode ECB untuk menghasilkan blok keystream, supaya
     * perilakunya identik dengan implementasi yang sudah diverifikasi.
     *
     * Catatan: kunci berukuran 32 byte (MD5 hex ASCII) sehingga AES-256.
     * Ini sesuai referensi independen: key = md5(...).hexdigest().encode()
     * dengan len(key) == 32 -> AES-256. Kunci 16 byte menghasilkan output salah.
     *
     * @param blockIndex indeks blok awal (offset / 16). Counter = iv + blockIndex.
     */
    fun ctrXor(key: ByteArray, iv: ByteArray, data: ByteArray, blockIndex: Long): ByteArray {
        if (data.isEmpty()) return data
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))

        val counter = ByteArray(16)
        System.arraycopy(iv, 0, counter, 0, 16)
        addCounter(counter, blockIndex)

        val out = ByteArray(data.size)
        val keystream = ByteArray(16)
        var off = 0
        while (off < data.size) {
            cipher.doFinal(counter, 0, 16, keystream, 0)
            val n = minOf(16, data.size - off)
            for (i in 0 until n) {
                out[off + i] = (data[off + i].toInt() xor keystream[i].toInt()).toByte()
            }
            addCounter(counter, 1L)
            off += 16
        }
        return out
    }

    /** Penjumlahan big-endian 128-bit: counter += add. */
    private fun addCounter(counter: ByteArray, add: Long) {
        var carry = add
        var i = 15
        while (i >= 0 && carry != 0L) {
            val sum = (counter[i].toLong() and 0xFF) + (carry and 0xFF)
            counter[i] = sum.toByte()
            carry = (carry ushr 8) + (sum ushr 8)
            i--
        }
    }

    /** Kunci file: MD5 dari nama file saja (basename), 32 byte ASCII. */
    fun fileKey(basename: String): ByteArray = md5Hex(basename).toByteArray(Charsets.US_ASCII)
}

// ============================================================================
// LOCAL PROXY
// Mendekripsi 64 KiB pertama sambil meneruskan sisanya apa adanya.
// Mendukung HTTP Range supaya ExoPlayer bisa seeking.
// ============================================================================
internal object AbyssProxy {

    private class Target(
        val upstream: String,
        val key: ByteArray,
        val referer: String
    ) {
        val iv: ByteArray = key.copyOf(16)
    }

    private val targets = ConcurrentHashMap<String, Target>()
    private var server: ServerSocket? = null

    @Volatile
    private var port: Int = 0

    private var seq: Int = 0

    /** Mendaftarkan URL video baru, mengembalikan URL proxy lokal. */
    fun register(upstream: String, basename: String): String {
        synchronized(this) {
            ensureStartedLocked()
            val id = "hy" + (seq++) + "_" + Integer.toHexString(upstream.hashCode())
            targets[id] = Target(upstream, AbyssCrypto.fileKey(basename), ABYSS_REFERER)
            return "http://127.0.0.1:$port/$id"
        }
    }

    private fun ensureStartedLocked() {
        if (server != null) return
        try {
            val srv = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            server = srv
            port = srv.localPort
            val thread = Thread {
                while (true) {
                    val client = try {
                        srv.accept()
                    } catch (e: Exception) {
                        break
                    }
                    Thread { handle(client) }.apply { isDaemon = true }.start()
                }
            }
            thread.isDaemon = true
            thread.name = "AbyssProxy"
            thread.start()
            Log.d(ABYSS_TAG, "proxy listening on 127.0.0.1:$port")
        } catch (e: Exception) {
            Log.e(ABYSS_TAG, "proxy start failed: ${e.message}")
        }
    }

    // ------------------------------------------------------------------
    private fun handle(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 30000
                val input = BufferedInputStream(s.getInputStream())
                val output = s.getOutputStream()

                val header = readHeaderBlock(input) ?: return
                val lines = header.split("\r\n")
                if (lines.isEmpty()) return

                val requestParts = lines[0].split(" ")
                if (requestParts.size < 2) return
                val method = requestParts[0].uppercase()
                val path = requestParts[1]

                var rangeHeader: String? = null
                for (i in 1 until lines.size) {
                    if (lines[i].startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = lines[i].substringAfter(":").trim()
                    }
                }

                val id = path.trimStart('/').substringBefore('?').substringBefore('#')
                val target = targets[id]
                if (target == null) {
                    writeError(output, 404, "not found")
                    return
                }

                if (method == "HEAD") {
                    serveHead(output, target)
                } else {
                    serveGet(output, target, rangeHeader)
                }
            }
        } catch (e: Exception) {
            Log.e(ABYSS_TAG, "handle error: ${e.message}")
        }
    }

    private fun readHeaderBlock(input: InputStream): String? {
        val buf = StringBuilder()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.isEmpty()) null else buf.toString()
            val c = b.toChar()
            buf.append(c)
            matched = when {
                matched == 0 && c == '\r' -> 1
                matched == 1 && c == '\n' -> 2
                matched == 2 && c == '\r' -> 3
                matched == 3 && c == '\n' -> 4
                else -> 0
            }
            if (matched == 4) return buf.toString()
            if (buf.length > 16384) return buf.toString()
        }
    }

    private fun openUpstream(target: Target, range: String): HttpURLConnection {
        val conn = URL(target.upstream).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.instanceFollowRedirects = true
        conn.connectTimeout = 20000
        conn.readTimeout = 30000
        conn.setRequestProperty("Range", range)
        conn.setRequestProperty("Referer", target.referer)
        conn.setRequestProperty("Origin", "https://abyssplayer.com")
        conn.setRequestProperty("User-Agent", ABYSS_UA)
        conn.setRequestProperty("Accept-Encoding", "identity")
        return conn
    }

    /** "bytes 0-1/320864256" -> 320864256 */
    private fun totalFromContentRange(value: String?): Long {
        if (value.isNullOrBlank()) return -1L
        val total = value.substringAfter('/', "")
        return total.toLongOrNull() ?: -1L
    }

    // ------------------------------------------------------------------
    private fun serveHead(output: OutputStream, target: Target) {
        val conn = openUpstream(target, "bytes=0-0")
        try {
            conn.responseCode
            val total = totalFromContentRange(conn.getHeaderField("Content-Range"))
            val sb = StringBuilder()
            sb.append("HTTP/1.1 200 OK\r\n")
            sb.append("Content-Type: video/mp4\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            if (total > 0) sb.append("Content-Length: ").append(total).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            output.write(sb.toString().toByteArray(Charsets.US_ASCII))
            output.flush()
        } finally {
            conn.disconnect()
        }
    }

    private fun serveGet(output: OutputStream, target: Target, rangeHeader: String?) {
        var start = 0L
        var endExclusive = -1L // -1 = sampai akhir

        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val from = spec.substringBefore('-').trim().toLongOrNull()
            val to = spec.substringAfter('-', "").trim().toLongOrNull()
            if (from != null) start = from
            if (to != null) endExclusive = to + 1
        }

        // CTR hanya bisa mulai di batas blok 16 byte, jadi minta ke upstream dari blok awal.
        val alignedStart = start - (start % 16)
        val skip = (start - alignedStart).toInt()

        val upstreamRange = if (endExclusive > 0) {
            "bytes=$alignedStart-${endExclusive - 1}"
        } else {
            "bytes=$alignedStart-"
        }

        val conn = openUpstream(target, upstreamRange)
        try {
            val code = conn.responseCode
            if (code != 200 && code != 206) {
                writeError(output, 502, "upstream $code")
                return
            }

            val total = run {
                val fromRange = totalFromContentRange(conn.getHeaderField("Content-Range"))
                if (fromRange > 0) fromRange
                else if (code == 200) (conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L)
                else -1L
            }
            // Kalau server mengabaikan Range (200), isi dimulai dari byte 0.
            val fromZero = code == 200
            val pos0 = if (fromZero) 0L else alignedStart
            val dropPrefix = if (fromZero) alignedStart + skip else skip.toLong()

            var realEnd: Long = when {
                endExclusive > 0 -> endExclusive
                total > 0 -> total
                else -> -1L
            }
            if (realEnd > 0 && total > 0 && realEnd > total) realEnd = total

            // Permintaan di luar akhir file.
            if (total > 0 && start >= total) {
                writeError(output, 416, "range not satisfiable")
                return
            }

            val contentLength = when {
                realEnd > 0 -> realEnd - start
                else -> -1L
            }

            val sb = StringBuilder()
            // Tanpa Range kita balas 200 (bukan 206) supaya ukuran total bisa dibaca ExoPlayer.
            sb.append(if (rangeHeader.isNullOrBlank()) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 206 Partial Content\r\n")
            sb.append("Content-Type: video/mp4\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            if (total > 0 && realEnd > 0) {
                sb.append("Content-Range: bytes ").append(start).append('-')
                    .append(realEnd - 1).append('/').append(total).append("\r\n")
            }
            if (contentLength >= 0) sb.append("Content-Length: ").append(contentLength).append("\r\n")
            sb.append("Connection: close\r\n\r\n")
            output.write(sb.toString().toByteArray(Charsets.US_ASCII))

            val body = BufferedInputStream(conn.inputStream, 64 * 1024)
            streamBody(body, output, target, pos0, dropPrefix, realEnd)
            output.flush()
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Menyalin isi file dari upstream ke client sambil mendekripsi 64 KiB pertama.
     *
     * @param pos0     posisi absolut upstream tempat pembacaan dimulai (kelipatan 16)
     * @param dropPrefix jumlah byte awal yang harus dibuang (permintaan client tidak
     *                 sejajar blok 16, atau server mengabaikan Range)
     * @param realEnd  posisi absolut akhir (eksklusif); -1 berarti sampai EOF
     */
    private fun streamBody(
        body: InputStream,
        output: OutputStream,
        target: Target,
        pos0: Long,
        dropPrefix: Long,
        realEnd: Long
    ) {
        var pos = pos0
        var toDrop = dropPrefix
        // realEnd adalah posisi absolut (eksklusif) di file;
        // jumlah byte yang harus dikirim ke client = realEnd - (pos0 + dropPrefix)
        var toWrite = if (realEnd > 0) realEnd - (pos0 + dropPrefix) else -1L

        val buf = ByteArray(64 * 1024)
        while (true) {
            if (toWrite == 0L) break

            var want = buf.size
            if (pos < ABYSS_ENCRYPTED_HEAD) {
                // Selalu kelipatan 16 supaya counter CTR tetap sejajar.
                val remainEnc = ABYSS_ENCRYPTED_HEAD - pos
                want = minOf(want.toLong(), remainEnc).toInt()
                want = (want / 16) * 16
                if (want == 0) want = 16
            } else if (toWrite > 0 && want > toWrite) {
                want = toWrite.toInt()
            }
            if (want <= 0) break

            val got = readFully(body, buf, want)
            if (got <= 0) break

            val chunk = if (pos < ABYSS_ENCRYPTED_HEAD) {
                AbyssCrypto.ctrXor(target.key, target.iv, buf.copyOf(got), pos / 16)
            } else {
                buf.copyOf(got)
            }

            var from = 0
            var len = chunk.size
            if (toDrop > 0) {
                val drop = minOf(toDrop, len.toLong()).toInt()
                from = drop
                len -= drop
                toDrop -= drop.toLong()
            }
            if (len > 0) {
                if (toWrite > 0 && len.toLong() > toWrite) len = toWrite.toInt()
                output.write(chunk, from, len)
                if (toWrite > 0) toWrite -= len
            }
            pos += got
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray, want: Int): Int {
        var total = 0
        while (total < want) {
            val n = input.read(buf, total, want - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun writeError(output: OutputStream, code: Int, message: String) {
        try {
            val bodyBytes = message.toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 $code Error\r\nContent-Type: text/plain\r\n" +
                "Content-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
            output.write(head.toByteArray(Charsets.US_ASCII))
            output.write(bodyBytes)
            output.flush()
        } catch (_: Exception) {
        }
    }
}

// ============================================================================
// EXTRACTOR
// ============================================================================
open class AbyssExtractor : ExtractorApi() {
    override var name = "Hydrax"
    override var mainUrl = "https://abyssplayer.com"
    override val requiresReferer = false

    data class DatasObject(
        val slug: String? = null,
        val md5_id: Long? = null,
        val user_id: Long? = null,
        val media: String? = null
    )

    data class Source(
        val label: String? = null,
        val res_id: Int? = null,
        val size: Long? = null,
        val codec: String? = null,
        val path: String? = null,
        val url: String? = null,
        val partSize: Long? = null,
        val status: Boolean? = null
    )

    data class FirstData(
        val res_id: Int? = null,
        val size: Long? = null,
        val codec: String? = null,
        val url: String? = null,
        val partSize: Long? = null
    )

    data class Mp4Data(
        val sources: List<Source>? = null,
        val domains: List<String>? = null,
        val fristDatas: List<FirstData>? = null
    )

    data class Root(val mp4: Mp4Data? = null)

    override suspend fun getUrl(url: String, referer: String?): List<ExtractorLink>? {
        val links = mutableListOf<ExtractorLink>()
        try {
            val origin = try {
                val u = java.net.URI(url)
                "${u.scheme}://${u.host}"
            } catch (e: Exception) {
                mainUrl
            }

            // Langkah 1: ambil halaman player, cari  const datas = "..."
            val html = app.get(
                url,
                headers = mapOf(
                    "User-Agent" to ABYSS_UA,
                    "Referer" to (referer ?: "$origin/")
                )
            ).text

            val datas = extractDatas(html)
            if (datas.isNullOrBlank()) {
                Log.e(ABYSS_TAG, "datas tidak ditemukan di $url")
                return links
            }

            // Langkah 2: base64 -> Latin-1 -> JSON
            val raw = android.util.Base64.decode(datas, android.util.Base64.DEFAULT)
            val jsonText = String(raw, Charsets.ISO_8859_1)
            val obj = tryParseJson<DatasObject>(jsonText)
            if (obj?.media.isNullOrBlank() || obj.slug == null || obj.md5_id == null || obj.user_id == null) {
                Log.e(ABYSS_TAG, "datas tidak lengkap")
                return links
            }

            // Langkah 3: dekripsi media
            val pass = "${obj.user_id}:${obj.slug}:${obj.md5_id}"
            val key = AbyssCrypto.md5Hex(pass).toByteArray(Charsets.US_ASCII)
            val iv = key.copyOf(16)
            val plain = AbyssCrypto.ctrXor(
                key, iv, AbyssCrypto.latin1Bytes(obj.media), 0L
            )
            val root = tryParseJson<Root>(String(plain, Charsets.UTF_8))
            val mp4 = root?.mp4 ?: return links

            // Sumber terbaik:
            //  - Kalau video TIDAK dipecah (partSize = 0) -> pakai sources[].path (file utuh).
            //  - Kalau dipecah (partSize > 0) -> sources[].path hanya berisi bagian pertama
            //    dan biasanya tanpa moov, jadi pakai fristDatas[].url (file .fd) yang
            //    berisi header MP4 yang valid (ftyp + moov) walau panjangnya terbatas.
            val split = mp4.sources?.any { (it.partSize ?: 0L) > 0L } == true

            val builders = mutableListOf<Pair<String, String>>() // url, label

            if (split) {
                Log.d(
                    ABYSS_TAG,
                    "video terpecah (partSize > 0). Server hanya menyajikan bagian pertama."
                )
                // Pakai .fd kalau ada; kalau tidak, jatuh ke file utama.
                mp4.fristDatas?.forEach { fd ->
                    val u = fd.url ?: return@forEach
                    if (u.isBlank()) return@forEach
                    val label = labelForResId(mp4, fd.res_id) ?: "${fd.res_id ?: ""}p"
                    builders.add(u to label)
                }
                // Bagian yang tidak punya .fd tetap ditawarkan lewat file utama.
                val covered: Set<Int> = mp4.fristDatas?.mapNotNull { it.res_id }?.toSet() ?: emptySet()
                mp4.sources?.forEach { src ->
                    val rid = src.res_id
                    if (rid != null && covered.contains(rid)) return@forEach
                    val direct = buildDirectUrl(src) ?: return@forEach
                    builders.add(direct to (src.label ?: ""))
                }
            } else {
                mp4.sources?.forEach { src ->
                    val direct = buildDirectUrl(src) ?: return@forEach
                    builders.add(direct to (src.label ?: ""))
                }
            }

            builders.forEach { item ->
                val direct = item.first
                val label = item.second
                // Kunci dekripsi memakai NAMA FILE (termasuk akhiran .fd bila ada).
                val basename = direct.substringAfterLast('/').substringBefore('?')

                val playUrl = try {
                    AbyssProxy.register(direct, basename)
                } catch (e: Exception) {
                    Log.e(ABYSS_TAG, "proxy gagal: ${e.message}")
                    null
                }
                if (playUrl == null) return@forEach

                links.add(
                    newExtractorLink(
                        source = name,
                        name = "$name ${label.trim()}".trim(),
                        url = playUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = ABYSS_REFERER
                        this.quality = getQualityFromName(label)
                        this.headers = mapOf(
                            "User-Agent" to ABYSS_UA,
                            "Referer" to ABYSS_REFERER
                        )
                    }
                )
            }
        } catch (e: Exception) {
            Log.e(ABYSS_TAG, "Error: ${e.message}")
        }
        return links
    }

    /** Menggabungkan sources[].url + sources[].path menjadi URL file utuh. */
    private fun buildDirectUrl(src: Source): String? {
        val base = src.url ?: return null
        val path = src.path ?: return null
        if (base.isBlank() || path.isBlank()) return null
        return "${base.trimEnd('/')}/${path.trimStart('/')}"
    }

    /** Mencari label (mis. "720p") untuk sebuah res_id dari daftar sources. */
    private fun labelForResId(mp4: Mp4Data, resId: Int?): String? {
        if (resId == null) return null
        val fromSources = mp4.sources?.firstOrNull { it.res_id == resId }?.label
        if (!fromSources.isNullOrBlank()) return fromSources
        return when (resId) {
            1 -> "144p"
            2 -> "360p"
            3 -> "480p"
            4 -> "720p"
            5 -> "1080p"
            7 -> "1440p"
            8 -> "2160p"
            else -> null
        }
    }

    /** Mengambil isi  const datas = "<base64>"  dari halaman. */
    private fun extractDatas(html: String): String? {
        val marker = "const datas = \""
        var from = html.indexOf(marker)
        if (from < 0) {
            val alt = "datas = \""
            from = html.indexOf(alt)
            if (from < 0) return null
            from += alt.length
        } else {
            from += marker.length
        }
        val to = html.indexOf("\";", from)
        if (to < 0) return null
        return html.substring(from, to)
    }
}
