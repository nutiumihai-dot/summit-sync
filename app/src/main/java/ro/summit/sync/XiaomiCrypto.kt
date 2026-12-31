package ro.summit.sync

import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** Semnarea și criptarea cererilor către cloudul Mi Fitness. Algoritm adaptat din mifit (MIT), vezi NOTICE.md. */
object XiaomiCrypto {
    fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    fun unb64(s: String): ByteArray = Base64.getMimeDecoder().decode(s)
    private fun sha(alg: String, b: ByteArray) = MessageDigest.getInstance(alg).digest(b)

    /** RC4 fără primii 1024 de octeți din șir; starea continuă între apelurile aceluiași obiect. */
    class Rc4(key: ByteArray) {
        private val s = IntArray(256) { it }
        private var i = 0
        private var j = 0
        init {
            require(key.isNotEmpty())
            var k = 0
            for (n in 0 until 256) { k = (k + s[n] + (key[n % key.size].toInt() and 255)) and 255; val t = s[n]; s[n] = s[k]; s[k] = t }
            apply(ByteArray(1024))
        }
        fun apply(d: ByteArray): ByteArray = ByteArray(d.size) { n ->
            i = (i + 1) and 255; j = (j + s[i]) and 255
            val t = s[i]; s[i] = s[j]; s[j] = t
            (d[n].toInt() xor s[(s[i] + s[j]) and 255]).toByte()
        }
    }

    fun nonce(nowMs: Long = System.currentTimeMillis()): String {
        val r = ByteArray(8).also { SecureRandom().nextBytes(it) }
        return b64(ByteBuffer.allocate(12).put(r).putInt((nowMs / 60_000).toInt()).array())
    }

    fun signedNonce(ssecurity: String, nonce: String): String = b64(sha("SHA-256", unb64(ssecurity) + unb64(nonce)))

    fun signature(method: String, path: String, params: Map<String, String>, signed: String): String =
        b64(sha("SHA-1", (listOf(method, path) + params.toSortedMap().map { "${it.key}=${it.value}" } + signed).joinToString("&").toByteArray()))

    fun encrypt(method: String, path: String, params: Map<String, String>, nonce: String, ssecurity: String): Map<String, String> {
        val signed = signedNonce(ssecurity, nonce)
        val plain = params.toSortedMap()
        plain["rc4_hash__"] = signature(method, path, params, signed)
        val rc = Rc4(unb64(signed))
        val enc = sortedMapOf<String, String>()
        for ((k, v) in plain) enc[k] = b64(rc.apply(v.toByteArray()))
        val sig = signature(method, path, enc, signed)
        return enc + mapOf("signature" to sig, "_nonce" to nonce)
    }

    fun decrypt(body: String, nonce: String, ssecurity: String): String =
        String(Rc4(unb64(signedNonce(ssecurity, nonce))).apply(unb64(body)), Charsets.UTF_8)

    /** Semnătura pentru schimbul de la autentificare. */
    fun clientSign(nonce: String, ssecurity: String): String = b64(sha("SHA-1", "nonce=$nonce&$ssecurity".toByteArray()))

    fun query(m: Map<String, String>): String =
        m.entries.joinToString("&") { URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8") }
}
