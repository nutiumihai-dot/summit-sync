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
        assertEquals(mapOf(1800L to 150L, 3600L to 7L), mergeSteps(perMinute(b), emptyMap(), "max30"))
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

    @Test fun pasi_reguliDeUnire() {
        val band = mapOf(0L to 100L, 60L to 20L); val phone = mapOf(0L to 80L, 60L to 50L, 1800L to 30L)
        assertEquals(mapOf(0L to 130L, 1800L to 30L), mergeSteps(band, phone, "max30"))
        assertEquals(mapOf(0L to 150L, 1800L to 30L), mergeSteps(band, phone, "max1"))
        assertEquals(mapOf(0L to 120L, 1800L to 30L), mergeSteps(band, phone, "bratara1"))
        val m = mergeAll(band, phone, mapOf(java.time.LocalDate.of(1970, 1, 1) to 160L), java.time.ZoneId.of("UTC"))
        assertEquals(0.0, m.errPct, 0.001); assertEquals(160L, m.recs.sumOf { it.count })
    }

    /** Zi purtată integral: totalul importat = totalul Mi Fitness, fără să adune încă o dată pedometrul Android. */
    @Test fun import_dinCloud() {
        val z = java.time.ZoneId.of("Europe/Bucharest"); val d = java.time.LocalDate.of(2026, 12, 29)
        val d0 = d.atStartOfDay(z).toInstant().epochSecond; val now = java.time.Instant.ofEpochSecond(d0 + 86400 + 3600)
        val h = d0 + 12 * 3600
        val steps = listOf(st("1", h, 1000), st("1", h + 60, 100), st("hlth.gen_a", h + 1800, 500))
        val hr = (0 until 150).map { Hr(java.time.Instant.ofEpochSecond(d0 + it * 600), 70) }
        val sm = mergeAll(perMinute(steps.filter { !it.phone }), perMinute(steps.filter { it.phone }), mapOf(d to 1600L), z)
        val c = CloudData(mapOf("steps" to steps), listOf(xrow(JSONObject().put("sid", "1").put("key", "indoor_riding").put("time", h).put("value",
            JSONObject().put("start_time", h).put("end_time", h + 1200).put("avg_hrm", 101).put("max_hrm", 130).toString()))!!), mapOf(d to 1600L), hr, emptyList(), emptyList(), emptyList(), sm)
        val pedo = listOf(StepRec(java.time.Instant.ofEpochSecond(h), java.time.Instant.ofEpochSecond(h + 60), 900, false))
        val r = buildResult(cloudInput(c, pedo, now, z), Request(d, d), "abcd")
        assertEquals("ok", r.getJSONObject("verificari").getString("V2"))
        val o = r.getJSONObject("zile").getJSONObject("2026-12-29")
        assertEquals("complet", o.getString("status"))
        assertEquals(1600L, o.getJSONObject("pasi").getLong("total"))
        val e = o.getJSONArray("antrenamente").getJSONObject(0)
        assertEquals("bicicleta_fixa", e.getString("tip"))
        assertEquals(101, e.getInt("pulsMediu")); assertEquals(130, e.getInt("pulsMaxim")); assertFalse(e.has("zone"))
        // cu pulsul des din Health Connect: medie și zone calculate; mostrele din afara antrenamentului nu intră
        val dense = (0..20).map { Hr(java.time.Instant.ofEpochSecond(h + it * 60 + 5), 110) } + Hr(java.time.Instant.ofEpochSecond(h + 7205), 200)
        val o2 = buildResult(cloudInput(c, pedo, now, z, hcHr = dense), Request(d, d), "abcd").getJSONObject("zile").getJSONObject("2026-12-29")
        assertTrue(o2.getJSONArray("antrenamente").getJSONObject(0).has("zone"))
        assertEquals(110, o2.getJSONObject("puls").getInt("maxim"))
    }

    /** 31 dec 2026: 31 min de mers pe brățară, dar pedometrul telefonului a prins doar 10 → plimbarea ieșea de 10 min. */
    @Test fun plimbare_pasiiPeMinutDinCloud() {
        val z = java.time.ZoneId.of("Europe/Bucharest"); val d = java.time.LocalDate.of(2026, 12, 29)
        val d0 = d.atStartOfDay(z).toInstant().epochSecond; val now = java.time.Instant.ofEpochSecond(d0 + 90000)
        val h = d0 + 14 * 3600 + 15 * 60
        // un minut de pauză la mijloc (sub prag) nu rupe plimbarea; telefonul din cloud nu se adună peste brățară
        val steps = (0 until 31).map { st("1", h + it * 60, if (it == 15) 20 else 106) } + (16 until 26).map { st("hlth.gen_a", h + it * 60, 100) }
        val hr = (0 until 150).map { Hr(java.time.Instant.ofEpochSecond(d0 + it * 600), 70) }
        val sm = mergeAll(perMinute(steps.filter { !it.phone }), perMinute(steps.filter { it.phone }), emptyMap(), z)
        val c = CloudData(mapOf("steps" to steps), emptyList(), emptyMap(), hr, emptyList(), emptyList(), emptyList(), sm)
        val pedo = (16 until 26).map { StepRec(java.time.Instant.ofEpochSecond(h + it * 60), java.time.Instant.ofEpochSecond(h + it * 60 + 60), 105, false) }
        val w = buildResult(cloudInput(c, pedo, now, z), Request(d, d), "abcd").getJSONObject("zile").getJSONObject("2026-12-29").getJSONArray("plimbari")
        assertEquals(1, w.length())
        val p = w.getJSONObject(0)
        assertEquals("14:15", p.getString("start")); assertEquals(31, p.getInt("min")); assertEquals(3200L, p.getLong("pasi")); assertFalse(p.has("est"))
    }
}
