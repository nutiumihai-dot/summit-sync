package ro.summit.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import java.security.SecureRandom
import java.time.Instant
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Mesajele nu conțin niciodată chei, adrese de sesiune sau corpul răspunsului. */
class XiaomiError(msg: String, val auth: Boolean = false, val confirmUrl: String? = null) : Exception(msg)

data class XiaomiSession(
    val userId: String, val cUserId: String, val serviceToken: String, val ssecurity: String,
    val passToken: String, val deviceId: String, val region: String, val renewed: Long,
) {
    fun json(): String = JSONObject().put("userId", userId).put("cUserId", cUserId).put("serviceToken", serviceToken)
        .put("ssecurity", ssecurity).put("passToken", passToken).put("deviceId", deviceId).put("region", region).put("renewed", renewed).toString()
    override fun toString() = "XiaomiSession(region=$region)"
    companion object {
        fun of(s: String) = JSONObject(s).run {
            XiaomiSession(getString("userId"), getString("cUserId"), getString("serviceToken"), getString("ssecurity"),
                getString("passToken"), getString("deviceId"), getString("region"), optLong("renewed"))
        }
    }
}

/** Cheia contului Xiaomi: criptată AES-GCM cu o cheie care nu poate ieși din Android Keystore. */
object XiaomiStore {
    private const val ALIAS = "summit-xiaomi"
    private fun file(ctx: Context) = File(ctx.noBackupFilesDir, "xiaomi.bin")
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    fun save(ctx: Context, s: XiaomiSession) {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val out = c.iv + c.doFinal(s.json().toByteArray())
        val tmp = File(ctx.noBackupFilesDir, "xiaomi.tmp")
        tmp.writeBytes(out)
        if (!tmp.renameTo(file(ctx))) throw IOException("nu pot salva sesiunea")
    }
    fun load(ctx: Context): XiaomiSession? = runCatching {
        val b = file(ctx).takeIf { it.exists() }?.readBytes() ?: return null
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12)) }
        XiaomiSession.of(String(c.doFinal(b, 12, b.size - 12)))
    }.getOrNull()
    fun exists(ctx: Context) = file(ctx).exists()
    fun clear(ctx: Context) { file(ctx).delete() }
}

class XiaomiChallenge(val loginUrl: String, val pollUrl: String, val deviceId: String, val cookies: Map<String, String>)

object Xiaomi {
    private const val SID = "miothealth"
    private const val ACCOUNT = "https://account.xiaomi.com"
    private const val PREFIX = "&&&START&&&"
    private val REGIONS = listOf("de", "sg", "us", "ru", "i2", "cn")

    /** Singurele servere cu care vorbește aplicația. */
    fun allowed(url: String): Boolean = runCatching {
        val u = URL(url)
        u.protocol == "https" && u.userInfo == null && (u.port == -1 || u.port == 443) &&
            (u.host.endsWith(".xiaomi.com") || u.host.endsWith(".mi.com"))
    }.getOrDefault(false)

    class Resp(val code: Int, val body: String, val cookies: Map<String, String>, val pragma: String?, val location: String? = null)

    fun parseCookies(h: List<String>): Map<String, String> = h.mapNotNull {
        val kv = it.substringBefore(';'); val i = kv.indexOf('=')
        if (i <= 0) null else kv.substring(0, i).trim() to kv.substring(i + 1).trim().trim('"')
    }.filter { it.second.isNotEmpty() && it.second != "EXPIRED" }.toMap()

    private fun get(url: String, cookies: Map<String, String> = emptyMap(), headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): Resp {
        if (!allowed(url)) throw XiaomiError("Adresă refuzată: nu e un server Xiaomi.")
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000; c.readTimeout = timeoutMs
            c.setRequestProperty("User-Agent", "SummitSync")
            if (cookies.isNotEmpty()) c.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            val code = c.responseCode
            val body = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            val set = c.headerFields.entries.filter { it.key?.equals("Set-Cookie", true) == true }.flatMap { it.value }
            return Resp(code, body, parseCookies(set), c.getHeaderField("Extension-Pragma"), c.getHeaderField("Location"))
        } finally { c.disconnect() }
    }

    private fun loginJson(r: Resp, what: String): JSONObject {
        if (r.code !in 200..299) throw XiaomiError("$what: HTTP ${r.code}", auth = r.code in 300..499)
        val o = runCatching { JSONObject(r.body.trim().removePrefix(PREFIX)) }.getOrNull() ?: throw XiaomiError("$what: răspuns neașteptat")
        val code = o.optInt("code", -1)
        if (code != 0) throw XiaomiError("$what: refuzat de Xiaomi (cod $code)", auth = true)
        return o
    }

    private class Login(val userId: String, val cUserId: String, val pass: String, val ssec: String, val nonce: String, val location: String)

    private fun parseLogin(r: Resp, what: String, known: XiaomiSession? = null): Login {
        val o = loginJson(r, what)
        if (o.optInt("securityStatus", 0) != 0) {
            val u = o.optString("notificationUrl").let { if (it.startsWith("http")) it else ACCOUNT + it }
            throw XiaomiError("Xiaomi cere o confirmare de securitate.", auth = true, confirmUrl = u.takeIf { allowed(it) })
        }
        val prag = r.pragma?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        fun id(k: String, old: String?) = o.optString(k).ifEmpty { r.cookies[k] ?: old ?: "" }
        val l = Login(id("userId", known?.userId), id("cUserId", known?.cUserId), id("passToken", known?.passToken),
            o.optString("ssecurity").ifEmpty { prag.optString("ssecurity") }, o.optString("nonce").ifEmpty { prag.optString("nonce") }, o.optString("location"))
        val miss = listOf("userId" to l.userId, "cUserId" to l.cUserId, "passToken" to l.pass, "ssecurity" to l.ssec, "nonce" to l.nonce, "location" to l.location)
            .filter { it.second.isEmpty() }.map { it.first }
        if (miss.isNotEmpty()) throw XiaomiError("$what: lipsesc ${miss.joinToString()}", auth = true)
        return l
    }

    private fun exchange(l: Login, deviceId: String, region: String): XiaomiSession {
        val q = XiaomiCrypto.query(mapOf("clientSign" to XiaomiCrypto.clientSign(l.nonce, l.ssec), "_userIdNeedEncrypt" to "true"))
        val r = get(l.location + (if ('?' in l.location) "&" else "?") + q)
        if (r.code != 200 && r.code != 302) throw XiaomiError("Schimbul de cheie: HTTP ${r.code}", auth = true)
        val tok = r.cookies["${SID}_serviceToken"] ?: r.cookies["serviceToken"] ?: throw XiaomiError("Schimbul de cheie: fără cheie în răspuns", auth = true)
        return XiaomiSession(l.userId, l.cUserId, tok, l.ssec, l.pass, deviceId, region, Instant.now().epochSecond)
    }

    // ---- conectare: utilizatorul aprobă pe pagina Xiaomi, în browser; aplicația doar așteaptă răspunsul

    suspend fun startLogin(): XiaomiChallenge = withContext(Dispatchers.IO) {
        val dev = ByteArray(8).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02X".format(it) }
        val r = get("$ACCOUNT/longPolling/loginUrl?" + XiaomiCrypto.query(mapOf("sid" to SID, "_json" to "true")), mapOf("deviceId" to dev))
        val o = loginJson(r, "Pornirea conectării")
        val login = o.optString("loginUrl"); val lp = o.optString("lp")
        if (!allowed(login) || !allowed(lp)) throw XiaomiError("Pornirea conectării: adresă neașteptată")
        XiaomiChallenge(browserUrl(login), lp, dev, r.cookies + ("deviceId" to dev))
    }

    /** Fără cont deja conectat în browser, Xiaomi redirecționează spre formular cu `_json=true`, care arată date brute în loc de pagină. */
    private fun browserUrl(login: String): String {
        val next = runCatching { get(login).location }.getOrNull() ?: return login
        return withoutJson(next).takeIf { allowed(it) } ?: login
    }

    fun withoutJson(u: String): String {
        val i = u.indexOf('?'); if (i < 0) return u
        return u.substring(0, i + 1) + u.substring(i + 1).split('&').filter { it != "_json=true" }.joinToString("&")
    }

    /** Android poate îngheța aplicația cât e browserul în față: conexiunea căzută se reia până la termen. */
    suspend fun waitLogin(ch: XiaomiChallenge, minutes: Long = 5): XiaomiSession = withContext(Dispatchers.IO) {
        val until = System.currentTimeMillis() + minutes * 60_000
        while (true) {
            val r = try { get(ch.pollUrl, ch.cookies, timeoutMs = 60_000) } catch (e: IOException) { null }
            if (r != null && r.code in 200..299) {
                val s = exchange(parseLogin(r, "Conectarea"), ch.deviceId, "")
                return@withContext s.copy(region = findRegion(s))
            }
            if (System.currentTimeMillis() > until) throw XiaomiError("Conectarea a expirat. Încearcă din nou.")
            delay(2000)
        }
        @Suppress("UNREACHABLE_CODE") throw IllegalStateException()
    }

    fun renew(s: XiaomiSession): XiaomiSession {
        val r = get("$ACCOUNT/pass/serviceLogin?" + XiaomiCrypto.query(mapOf("sid" to SID, "_json" to "true")),
            mapOf("userId" to s.userId, "passToken" to s.passToken, "deviceId" to s.deviceId))
        return exchange(parseLogin(r, "Reînnoirea", s), s.deviceId, s.region)
    }

    /** Serverul pe care e înregistrat contul; dacă sunt mai multe, cel cu cei mai noi pași. */
    private suspend fun findRegion(s: XiaomiSession): String {
        val found = mutableListOf<String>(); val failed = mutableListOf<String>()
        for (r in REGIONS) try {
            val o = call(s.copy(region = r), "/healthapp/region/user_region", null, "/region/user_region")
            if (o.optJSONObject("result")?.optString("region") == r) found += r
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; failed += r }
        if (found.size == 1) return found[0]
        if (found.isEmpty()) throw XiaomiError("Nu găsesc serverul contului" + if (failed.isEmpty()) "." else " (fără răspuns: ${failed.joinToString()}).")
        val now = Instant.now().epochSecond
        return found.maxByOrNull { r ->
            runCatching {
                rows(call(s.copy(region = r), AGG, JSONObject().put("tag", "daily_report").put("key", "steps").put("reverse", true).put("limit", 1)
                    .put("start_time", now - 92 * 86400L).put("end_time", now + 86400)).optJSONObject("result"), "data_list").maxOfOrNull { it.optLong("time") } ?: 0L
            }.getOrDefault(0L)
        }!!
    }

    // ---- citire

    const val AGG = "/app/v1/data/get_aggregated_fitness_data_by_time"
    const val RAW = "/app/v1/data/get_fitness_data_by_time"
    const val SPORT = "/app/v1/data/get_sport_records_by_time"

    fun rows(res: JSONObject?, key: String): List<JSONObject> {
        val a = res?.optJSONArray(key) ?: JSONArray()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    }

    private fun call(s: XiaomiSession, path: String, data: JSONObject?, signPath: String = path): JSONObject {
        val nonce = XiaomiCrypto.nonce()
        val p = if (data == null) emptyMap() else mapOf("data" to data.toString())
        val q = XiaomiCrypto.encrypt("GET", signPath, p, nonce, s.ssecurity)
        val host = if (s.region == "cn") "hlth.io.mi.com" else "${s.region}.hlth.io.mi.com"
        val r = get("https://$host$path?" + XiaomiCrypto.query(q),
            mapOf("serviceToken" to s.serviceToken, "cUserId" to s.cUserId, "userId" to s.userId), mapOf("region_tag" to s.region))
        if (r.code == 401) throw XiaomiError("Sesiunea Xiaomi a expirat.", auth = true)
        if (r.code !in 200..299) throw XiaomiError("Cloud Xiaomi: HTTP ${r.code}")
        val o = runCatching { JSONObject(XiaomiCrypto.decrypt(r.body.trim(), nonce, s.ssecurity)) }.getOrNull()
            ?: throw XiaomiError("Cloud Xiaomi: răspuns pe care nu îl pot descifra")
        val code = o.optInt("code", -1)
        if (code != 0) throw XiaomiError("Cloud Xiaomi: cod $code")
        return o
    }

    /** Citește cu sesiunea salvată; la 401 o reînnoiește o singură dată și salvează cheia nouă. */
    class Client(private val ctx: Context, var session: XiaomiSession) {
        private var renewed = false
        private fun json(path: String, data: JSONObject): JSONObject = try { call(session, path, data) } catch (e: XiaomiError) {
            if (!e.auth || renewed) throw e
            renewed = true
            session = renew(session).also { XiaomiStore.save(ctx, it) }
            call(session, path, data)
        }

        suspend fun paged(path: String, req: JSONObject, list: String = "data_list"): List<JSONObject> = withContext(Dispatchers.IO) {
            val out = mutableListOf<JSONObject>()
            var next = ""
            for (page in 0 until 100) {
                val o = JSONObject(req.toString()); if (next.isNotEmpty()) o.put("next_key", next)
                val res = json(path, o).optJSONObject("result") ?: return@withContext out
                out += rows(res, list)
                if (!res.optBoolean("has_more")) return@withContext out
                val nk = res.optString("next_key")
                if (nk.isEmpty() || nk == next) throw XiaomiError("Cloud Xiaomi: listă întreruptă")
                next = nk
                delay(250)
            }
            throw XiaomiError("Cloud Xiaomi: prea multe pagini")
        }

        /** Serverul sare peste primul grup de mostre: cerem o zi în plus și păstrăm doar fereastra. */
        suspend fun raw(key: String, a: Instant, b: Instant): List<JSONObject> =
            paged(RAW, JSONObject().put("key", key).put("start_time", a.epochSecond - 86400).put("end_time", b.epochSecond).put("reverse", true))
                .filter { it.optLong("time") in a.epochSecond..b.epochSecond && !it.optBoolean("deleted") }
    }
}
