package ro.summit.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Vectorii de criptare vin din testele mifit (date sintetice). */
class XiaomiTest {
    private val ss = XiaomiCrypto.b64("0123456789abcdef0123456789abcdef".toByteArray())
    private val nonce = XiaomiCrypto.b64(ByteArray(12))
    private val path = "/app/v1/data/get_fitness_data_by_time"
    private val msg = """{"key":"steps","start_time":1,"end_time":2}"""

    @Test fun criptare_vectoriCunoscuti() {
        assertEquals("msM0Gsa1tYZwJUU8Bu0wZZEXz9v+NMbYEDzJlN+WSnc=", XiaomiCrypto.signedNonce(ss, nonce))
        assertEquals("TzhG31uu/YtfYD99nazi6PaAxnc=", XiaomiCrypto.signature("GET", path, mapOf("data" to msg), XiaomiCrypto.signedNonce(ss, nonce)))
        val e = XiaomiCrypto.encrypt("GET", path, mapOf("data" to msg), nonce, ss)
        assertEquals("LhV6GC/cdzfsukkktc8Ze7tM69kjSwYLxAth3zzKkyDsno+zuNNhmiXTOQ==", e["data"])
        assertEquals("raAnUDjtsiF4TdkYZSWhXfXSfNw3D0vW8Lq3DQ==", e["rc4_hash__"])
        assertEquals("ia5lpFuRcw4FmKEUoFqstrHsCAc=", e["signature"])
        assertEquals("""{"code":0,"result":{"ok":true}}""", XiaomiCrypto.decrypt("LhVyEjKbby+v4g4mo55ANbwasNB1exlAkxoxkGibzA==", nonce, ss))
        assertEquals(12, XiaomiCrypto.unb64(XiaomiCrypto.nonce()).size)
    }

    @Test fun doarServereXiaomi() {
        assertTrue(Xiaomi.allowed("https://de.hlth.io.mi.com/app/v1/x"))
        assertTrue(Xiaomi.allowed("https://account.xiaomi.com/pass"))
        for (u in listOf("http://account.xiaomi.com/", "https://account.xiaomi.com.rau.ro/", "https://raumi.com/", "https://x@rau.ro/", "https://a:b@account.xiaomi.com/", "text"))
            assertFalse(u, Xiaomi.allowed(u))
    }

    @Test fun paginaDeConectare_faraJson() {
        assertEquals("https://account.xiaomi.com/pass/serviceLogin?callback=a%26_json%3Dtrue&sid=passport",
            Xiaomi.withoutJson("https://account.xiaomi.com/pass/serviceLogin?callback=a%26_json%3Dtrue&_json=true&sid=passport"))
        assertEquals("https://account.xiaomi.com/x", Xiaomi.withoutJson("https://account.xiaomi.com/x"))
    }

    @Test fun cookies() {
        val c = Xiaomi.parseCookies(listOf("serviceToken=\"a=b/c==\"; Path=/; Secure", "gol=; Path=/", "vechi=EXPIRED; Path=/"))
        assertEquals(mapOf("serviceToken" to "a=b/c=="), c)
    }

    private fun row(sid: String, t: Long, v: JSONObject) = xrow(JSONObject().put("sid", sid).put("time", t).put("value", v.toString()))!!
    private fun st(sid: String, t: Long, n: Int) = row(sid, t, JSONObject().put("steps", n))

    @Test fun pasi_minutulDublatNuSeAduna() {
        val b = listOf(st("1", 1800, 100), st("1", 1800, 100), st("1", 1860, 50), st("1", 3600, 7))
        assertEquals(157L, perMinute(b).values.sum())
        assertEquals(listOf(150L, 7L), stepBlocks(b, true).map { it.count })
        assertTrue(st("hlth.gen_x", 0, 1).phone); assertFalse(b[0].phone)
    }

    @Test fun somn_fazeDubluriSiTelefon() {
        val v = JSONObject().put("bedtime", 1000).put("wake_up_time", 5000).put("items", JSONArray()
            .put(JSONObject().put("start_time", 900).put("end_time", 2000).put("state", 3))
            .put(JSONObject().put("start_time", 2000).put("end_time", 4000).put("state", 2))
            .put(JSONObject().put("start_time", 4000).put("end_time", 5000).put("state", 4)))
        val bare = JSONObject().put("bedtime", 1000).put("wake_up_time", 5000)
        val s = xSleeps(listOf(row("1", 5000, bare), row("1", 5000, v), row("hlth.gen_a", 9000, JSONObject().put("bedtime", 500).put("wake_up_time", 9000))))
        assertEquals(1, s.size)
        assertEquals(listOf(4, 5, 6), s[0].stages.map { it.type })
        assertEquals(1000L, s[0].stages[0].start.epochSecond)
    }
}
