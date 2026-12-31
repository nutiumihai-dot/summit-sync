package ro.summit.sync

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.StepsRecord
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Un rând din cloud. `phone` = fluxul generat de telefon (`hlth.gen_*`), separat de brățară. */
data class XRow(val sid: String, val time: Long, val v: JSONObject) { val phone get() = sid.startsWith("hlth.gen_") }

fun xrow(o: JSONObject): XRow? = runCatching { XRow(o.optString("sid"), o.getLong("time"), JSONObject(o.getString("value"))) }.getOrNull()

private fun at(s: Long): Instant = Instant.ofEpochSecond(s)

/** Pașii pe minut ai unei surse, uniți în blocuri de 30 min, ca înregistrările de până acum din Health Connect. */
fun stepBlocks(rows: List<XRow>, band: Boolean): List<StepRec> =
    perMinute(rows).entries.groupBy { it.key / 1800 }.map { (b, m) -> StepRec(at(b * 1800), at(b * 1800 + 1800), m.sumOf { it.value }, band) }.sortedBy { it.start }

/** Același minut poate veni de două ori (retrimis sau din mai multe surse): se ia valoarea mai mare, nu suma. */
fun perMinute(rows: List<XRow>): Map<Long, Long> {
    val m = sortedMapOf<Long, Long>()
    for (r in rows) { val n = r.v.optLong("steps"); if (n > 0) { val k = r.time / 60 * 60; m[k] = maxOf(m[k] ?: 0, n) } }
    return m
}

fun xSleeps(rows: List<XRow>): List<Sleep> = rows.filter { !it.phone }.flatMap { r ->
    val seg = Xiaomi.rows(r.v, "segment_details").ifEmpty { listOf(r.v) }
    seg.mapNotNull { v ->
        val a = v.optLong("bedtime"); val b = v.optLong("wake_up_time")
        if (a <= 0 || b <= a) null
        else Sleep(at(a), at(b), Xiaomi.rows(v, "items").mapNotNull { i ->
            val x = maxOf(a, i.optLong("start_time")); val y = minOf(b, i.optLong("end_time"))
            val t = when (i.optInt("state")) { 2 -> 5; 3 -> 4; 4 -> 6; 5 -> 1; else -> 0 }   // profund, ușor, REM, treaz
            if (y > x) Stage(at(x), at(y), t) else null
        })
    }
}.groupBy { it.start to it.end }.map { (_, l) -> l.maxByOrNull { it.stages.size }!! }.sortedBy { it.start }

fun xSport(type: Int): Int = when (type) { 1 -> 56; 6 -> 8; 308 -> 70; else -> 0 }

/** Raport de test: ce are cloudul pe fiecare zi și cum ar ieși pașii. Nu schimbă importul. */
suspend fun cloudReport(ctx: Context, s0: XiaomiSession, days: Long = 4): String {
    val z = ZoneId.systemDefault(); val now = Instant.now(); val today = LocalDate.now(z)
    val from = today.minusDays(days - 1); val a = from.atStartOfDay(z).toInstant()
    val cl = Xiaomi.Client(ctx, s0)
    val sb = StringBuilder("Summit Sync ${BuildConfigInfo.version(ctx)} · test cloud Xiaomi · ${iso(now, z)}\nserver: ${s0.region}\n")
    val sids = linkedMapOf<String, String>()
    fun src(r: XRow) = if (r.phone) "telefon" else sids.getOrPut(r.sid) { "brățară/sursa ${sids.size + 1}" }
    suspend fun load(key: String, start: Instant): List<XRow> = try {
        val l = cl.raw(key, start, now).mapNotNull { xrow(it) }
        sb.append("\n[$key] ${l.size} rânduri\n")
        l.groupBy { src(it) }.forEach { (n, r) -> sb.append("  $n: ${r.size}, ${iso(at(r.minOf { it.time }), z)} … ${iso(at(r.maxOf { it.time }), z)}\n") }
        l.firstOrNull()?.let { sb.append("  câmpuri: ${it.v.keys().asSequence().toList().sorted().joinToString()}\n") }
        l
    } catch (e: XiaomiError) { if (e.auth) throw e; sb.append("\n[$key] EROARE ${e.message}\n"); emptyList() }

    val steps = load("steps", a)
    val hr = load("heart_rate", a)
    val spo2 = load("spo2", a)
    load("stress", a)
    val sleep = load("sleep", a.minusSeconds(86400))
    val sport = try {
        cl.paged(Xiaomi.SPORT, JSONObject().put("start_time", a.epochSecond - 1).put("end_time", now.epochSecond).put("reverse", true).put("limit", 50), "sport_records")
            .filter { !it.optBoolean("deleted") }.mapNotNull { xrow(it) }.filter { !it.phone }
    } catch (e: XiaomiError) { if (e.auth) throw e; sb.append("\n[antrenamente] EROARE ${e.message}\n"); emptyList() }
    sb.append("\n[antrenamente] ${sport.size}\n")
    sport.forEach { sb.append("  ${iso(at(it.v.optLong("start_time", it.time)), z)}, ${it.v.optLong("duration") / 60} min, tip ${it.v.optInt("sport_type")}, puls ${it.v.optInt("avg_hrm")}/${it.v.optInt("max_hrm")}\n") }

    val daily = try {
        cl.paged(Xiaomi.AGG, JSONObject().put("tag", "daily_report").put("key", "steps").put("reverse", true).put("limit", 50)
            .put("start_time", from.minusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()).put("end_time", today.atStartOfDay(ZoneOffset.UTC).toEpochSecond()))
            .mapNotNull { xrow(it) }.associate { at(it.time).atZone(ZoneOffset.UTC).toLocalDate() to it.v.optLong("steps") }
    } catch (e: XiaomiError) { if (e.auth) throw e; sb.append("\n[total pe zi] EROARE ${e.message}\n"); emptyMap() }

    // pedometrul telefonului, din Health Connect (fără ce scrie Mi Fitness acolo)
    val hcPhone = runCatching {
        readAll(HealthConnectClient.getOrCreate(ctx), StepsRecord::class, a, now).filterIsInstance<StepsRecord>()
            .filter { it.metadata.dataOrigin.packageName != BAND_PKG }.map { StepRec(it.startTime, it.endTime, it.count, false) }
    }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it; sb.append("\nHealth Connect: nu pot citi pașii telefonului\n"); emptyList() }

    val band = steps.filter { !it.phone }; val gen = steps.filter { it.phone }
    val hrs = hr.filter { !it.phone && it.v.optInt("bpm") > 0 }.map { Hr(at(it.time), it.v.optInt("bpm")) }.distinctBy { it.t }.sortedBy { it.t }
    val ox = spo2.filter { !it.phone && it.v.optInt("spo2") > 0 }.map { Spo2(at(it.time), it.v.optInt("spo2")) }.distinctBy { it.t }.sortedBy { it.t }
    val sleeps = xSleeps(sleep)
    val last = listOfNotNull(hrs.lastOrNull()?.t, ox.lastOrNull()?.t).maxOrNull()
    val ex = sport.mapNotNull { r ->
        val x = r.v.optLong("start_time", r.time); val y = r.v.optLong("end_time")
        if (y > x) Exercise(at(x), at(y), xSport(r.v.optInt("sport_type")), null, (r.v.optDouble("distance", 0.0) / 1000).takeIf { it > 0 }) else null
    }
    fun input(phone: List<StepRec>) = Input(z, now, true, last != null, last, last, hrs, stepBlocks(band, true) + phone, sleeps, ex, emptyList(), spo2 = ox.map { it.t }, spo2Pct = ox)
    val inp = input(hcPhone)
    val merged = mergeSleeps(sleeps)
    sb.append("\nPE ZILE (ultima mostră de la brățară: ${last?.let { iso(it, z) } ?: "niciuna"})\n")
    var d = from
    while (!d.isAfter(today)) {
        val (d0, d1) = dayBounds(d, z)
        fun day(m: Map<Long, Long>) = m.filterKeys { it >= d0.epochSecond && it < d1.epochSecond }
        val bm = day(perMinute(band)); val gm = day(perMinute(gen))
        val c = computeDay(d, inp, merged, minOf(now, last ?: now)).json
        val p = c.getJSONObject("pasi")
        sb.append("\n$d · purtare ${c.getInt("purtat")}% (${c.getString("status")})\n")
        sb.append("  pași: Mi Fitness total ${daily[d] ?: "—"} | brățară ${bm.values.sum()} | telefon (cloud) ${gm.values.sum()} | telefon (Health Connect) ${stepBins(hcPhone, d0, d1, 60).second.sum()}\n")
        sb.append("  minute în care numără ambele: ${bm.keys.count { it in gm }}\n")
        sb.append("  CALCUL SUMMIT: ${p.getLong("total")} = brățară ${p.getLong("bratara")} + telefon ${p.getLong("telefon")}\n")
        sb.append("  puls: ${hrs.count { it.t >= d0 && it.t < d1 }} mostre · SpO2: ${ox.count { it.t >= d0 && it.t < d1 }}\n")
        val n = sleepFor(d, merged, z)
        sb.append("  somn: ${n.night?.let { "${hm(it.start, z)}–${hm(it.end, z)}, ${it.stages.size} faze" } ?: "—"}${if (n.naps.isNotEmpty()) " + ${n.naps.size} de zi" else ""}\n")
        d = d.plusDays(1)
    }
    return sb.toString()
}
