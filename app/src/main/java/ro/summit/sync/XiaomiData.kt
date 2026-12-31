package ro.summit.sync

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/** Un rând din cloud. `phone` = fluxul generat de telefon (`hlth.gen_*`), separat de brățară. */
data class XRow(val sid: String, val time: Long, val v: JSONObject, val key: String = "") { val phone get() = sid.startsWith("hlth.gen_") }

fun xrow(o: JSONObject): XRow? = runCatching { XRow(o.optString("sid"), o.getLong("time"), JSONObject(o.getString("value")), o.optString("key")) }.getOrNull()

private fun at(s: Long): Instant = Instant.ofEpochSecond(s)

/** Reguli de unire brățară + telefon: max pe blocuri de N minute, sau brățara în fiecare minut în care a numărat. */
val STEP_RULES = listOf("max30", "max15", "max10", "max5", "max1", "bratara1")

/** Pașii uniți, în blocuri de 30 min (ca înregistrările de până acum ale Mi Fitness din Health Connect): început → pași. */
fun mergeSteps(band: Map<Long, Long>, phone: Map<Long, Long>, rule: String): Map<Long, Long> {
    val out = sortedMapOf<Long, Long>()
    val w = if (rule == "bratara1") 60L else rule.removePrefix("max").toLong() * 60
    fun bins(m: Map<Long, Long>) = m.entries.groupBy({ it.key / w * w }, { it.value }).mapValues { it.value.sum() }
    val b = bins(band); val p = bins(phone)
    for (k in b.keys + p.keys) {
        val x = b[k] ?: 0; val y = p[k] ?: 0
        val h = k / 1800 * 1800
        out[h] = (out[h] ?: 0) + if (rule == "bratara1") (if (x > 0) x else y) else maxOf(x, y)
    }
    return out
}

class StepMerge(val rule: String, val errPct: Double, val blocks: Map<Long, Long>) {
    val recs get() = blocks.filter { it.value > 0 }.map { (k, n) -> StepRec(at(k), at(k + 1800), n, true) }
}

/** Regula Mi Fitness, confirmată pe 31 dec 2026: max(brățară, telefon) pe 30 min dă exact totalul din aplicație. */
const val STEP_RULE = "max30"

fun mergeAll(band: Map<Long, Long>, phone: Map<Long, Long>, daily: Map<LocalDate, Long>, z: ZoneId): StepMerge {
    val totals = daily.filter { it.value > 0 }
    val m = mergeSteps(band, phone, STEP_RULE)
    val err = totals.entries.sumOf { (d, n) -> kotlin.math.abs(dayTotal(m, d, z) - n) }
    return StepMerge(STEP_RULE, if (totals.isEmpty()) 0.0 else 100.0 * err / totals.values.sum(), m)
}

fun dayTotal(m: Map<Long, Long>, d: LocalDate, z: ZoneId): Long {
    val (a, b) = dayBounds(d, z)
    return m.filterKeys { it >= a.epochSecond && it < b.epochSecond }.values.sum()
}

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

/** Numele sportului din cloud → tipul Health Connect folosit de exName. Necunoscut = „altul”. */
fun xSport(key: String, type: Int): Int = when (key) {
    "strength_training", "dumbbell_training", "barbell_training", "functional_training", "physical_training", "weight_lifting",
    "upper_limb_training", "lower_limb_training", "back_training" -> 70
    "indoor_riding", "spinning" -> 9
    "outdoor_riding" -> 8
    "outdoor_walking", "indoor_walking", "walking_machine", "race_walking" -> 79
    "outdoor_running", "playground_running", "trail_run" -> 56
    "indoor_running" -> 57
    "outdoor_hiking", "cross_hiking" -> 37
    "elliptical_trainer" -> 25
    "pool_swimming" -> 74
    "open_swimming" -> 73
    else -> when (type) { 1 -> 56; 6 -> 8; 308 -> 70; else -> 0 }
}

/** Tot ce trebuie pentru import, citit din cloud. O citire esențială eșuată oprește importul: nu scriem zile pe jumătate. */
class CloudData(
    val rows: Map<String, List<XRow>>, val sport: List<XRow>, val daily: Map<LocalDate, Long>,
    val hr: List<Hr>, val spo2: List<Spo2>, val resting: List<Resting>, val sleeps: List<Sleep>, val steps: StepMerge,
) {
    val band = perMinute(rows["steps"].orEmpty().filter { !it.phone })
    val phone = perMinute(rows["steps"].orEmpty().filter { it.phone })
    val last: Instant? = listOfNotNull(hr.lastOrNull()?.t, spo2.lastOrNull()?.t).maxOrNull()
}

suspend fun loadCloud(ctx: Context, session: XiaomiSession, from: LocalDate, now: Instant): CloudData {
    val z = ZoneId.systemDefault(); val today = now.atZone(z).toLocalDate()
    val a = from.atStartOfDay(z).toInstant()
    val cl = Xiaomi.Client(ctx, session)
    suspend fun load(key: String, start: Instant, optional: Boolean = false): List<XRow> = try {
        cl.raw(key, start, now).mapNotNull { xrow(it) }
    } catch (e: XiaomiError) { if (e.auth || !optional) throw e; emptyList() }
    val hrFrom = minOf(a.minusSeconds(12 * 3600), now.minusSeconds(72 * 3600))   // ca loadInput
    val rows = linkedMapOf(
        "steps" to load("steps", a), "heart_rate" to load("heart_rate", hrFrom), "sleep" to load("sleep", a.minusSeconds(8 * 86400)),
        "spo2" to load("spo2", hrFrom, true), "resting_heart_rate" to load("resting_heart_rate", a, true), "stress" to load("stress", hrFrom, true))
    fun wear(k: String) = rows[k].orEmpty().filter { !it.phone }
    val sport = cl.paged(Xiaomi.SPORT, JSONObject().put("start_time", a.epochSecond - 1).put("end_time", now.epochSecond).put("reverse", true).put("limit", 50), "sport_records")
        .filter { !it.optBoolean("deleted") }.mapNotNull { xrow(it) }.filter { !it.phone }
    val daily = cl.paged(Xiaomi.AGG, JSONObject().put("tag", "daily_report").put("key", "steps").put("reverse", true).put("limit", 50)
        .put("start_time", from.minusDays(1).atStartOfDay(ZoneOffset.UTC).toEpochSecond()).put("end_time", today.atStartOfDay(ZoneOffset.UTC).toEpochSecond()))
        .mapNotNull { xrow(it) }.associate { at(it.time).atZone(ZoneOffset.UTC).toLocalDate() to it.v.optLong("steps") }
    val st = rows["steps"].orEmpty()
    // somnul proaspăt pe care Mi Fitness îl mai procesează nu se ia; importul spune „procesare”
    val sl = wear("sleep").filterNot { (it.v.optBoolean("is_uncomplete") || it.v.optInt("is_uncomplete") == 1) && now.epochSecond - it.v.optLong("wake_up_time") < 3 * 3600 }
    return CloudData(rows, sport, daily,
        hr = wear("heart_rate").filter { it.v.optInt("bpm") in 25..240 }.map { Hr(at(it.time), it.v.optInt("bpm")) }.distinctBy { it.t }.sortedBy { it.t },
        spo2 = wear("spo2").filter { it.v.optInt("spo2") in 50..100 }.map { Spo2(at(it.time), it.v.optInt("spo2")) }.distinctBy { it.t }.sortedBy { it.t },
        resting = wear("resting_heart_rate").filter { it.v.optInt("bpm") in 25..150 }.map { Resting(at(it.v.optLong("date_time", it.time)), it.v.optInt("bpm")) }.sortedBy { it.t },
        sleeps = xSleeps(sl),
        steps = mergeAll(perMinute(st.filter { !it.phone }), perMinute(st.filter { it.phone }), daily, z))
}

/** Pedometrul telefonului rămâne din Health Connect (fără ce scrie Mi Fitness acolo), ca până acum. */
suspend fun hcPhoneSteps(ctx: Context, a: Instant, now: Instant): List<StepRec> = try {
    readAll(HealthConnectClient.getOrCreate(ctx), StepsRecord::class, a, now).filterIsInstance<StepsRecord>()
        .filter { it.metadata.dataOrigin.packageName != BAND_PKG }.map { StepRec(it.startTime, it.endTime, it.count, false) }
} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { emptyList() }

/** Pulsul des din antrenamente: în cloud vin doar câteva mostre, dar Mi Fitness trimite antrenamentele în Health Connect. */
suspend fun hcBandHr(ctx: Context, a: Instant, now: Instant): List<Hr> = try {
    readAll(HealthConnectClient.getOrCreate(ctx), HeartRateRecord::class, a, now).filterIsInstance<HeartRateRecord>()
        .filter { it.metadata.dataOrigin.packageName == BAND_PKG }.flatMap { r -> r.samples.map { Hr(it.time, it.beatsPerMinute.toInt()) } }
} catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { emptyList() }

fun cloudInput(c: CloudData, hcPhone: List<StepRec>, now: Instant, z: ZoneId, alarms: List<AlarmEv> = emptyList(), hcHr: List<Hr> = emptyList()): Input {
    val ex = c.sport.mapNotNull { r ->
        val x = r.v.optLong("start_time", r.time); val y = r.v.optLong("end_time")
        if (y > x) Exercise(at(x), at(y), xSport(r.key, r.v.optInt("sport_type")), if (r.key == "flexibility_training") "mobilitate" else null,
            (r.v.optDouble("distance", 0.0) / 1000).takeIf { it > 0 }, r.v.optInt("avg_hrm").takeIf { it > 0 }, r.v.optInt("max_hrm").takeIf { it > 0 }) else null
    }
    val hr = (c.hr + hcHr.filter { h -> ex.any { h.t >= it.start && h.t <= it.end } }).distinctBy { it.t }.sortedBy { it.t }
    return Input(z, now, true, c.last != null && c.last >= now.minusSeconds(72 * 3600), c.last, c.last, hr, c.steps.recs + hcPhone, c.sleeps, ex,
        c.resting, alarms, c.spo2.map { it.t }, c.spo2, cloud = true,
        walkMin = (c.band.keys + c.phone.keys).associateWith { maxOf(c.band[it] ?: 0L, c.phone[it] ?: 0L) })
}

suspend fun loadCloudInput(ctx: Context, session: XiaomiSession, req: Request): Pair<Input, CloudData> {
    val z = ZoneId.systemDefault(); val now = Instant.now()
    val c = loadCloud(ctx, session, req.from, now)
    val a = req.from.atStartOfDay(z).toInstant()
    return cloudInput(c, hcPhoneSteps(ctx, a, now), now, z, readAlarmLog(ctx), hcBandHr(ctx, a, now)) to c
}

/** Raport de test: ce are cloudul pe fiecare zi și cum ies pașii. Nu scrie nimic. */
suspend fun cloudReport(ctx: Context, s0: XiaomiSession, days: Long = 4): String {
    val z = ZoneId.systemDefault(); val now = Instant.now(); val today = LocalDate.now(z)
    val from = today.minusDays(days - 1)
    val c = loadCloud(ctx, s0, from, now)
    val hcPhone = hcPhoneSteps(ctx, from.atStartOfDay(z).toInstant(), now)
    val inp = cloudInput(c, hcPhone, now, z, hcHr = hcBandHr(ctx, from.atStartOfDay(z).toInstant(), now))
    val sb = StringBuilder("Summit Sync ${BuildConfigInfo.version(ctx)} · test cloud Xiaomi · ${iso(now, z)}\nserver: ${s0.region}\n\n")
    c.rows.forEach { (k, l) -> sb.append("$k: ${l.size}${l.maxOfOrNull { it.time }?.let { ", ultimul ${iso(at(it), z)}" } ?: ""}\n") }
    sb.append("\nregula de pași: ${c.steps.rule}, abatere ${"%.1f".format(c.steps.errPct)}% față de Mi Fitness\n")
    c.sport.forEach { r ->
        val x = r.v.optLong("start_time", r.time); val y = r.v.optLong("end_time")
        sb.append("antrenament ${iso(at(x), z)}, ${r.v.optLong("duration") / 60} min, ${r.key}/${r.v.optInt("sport_type")} → ${exName(xSport(r.key, r.v.optInt("sport_type")))}, puls: ${c.hr.count { it.t.epochSecond in x..y }} mostre în cloud, ${inp.hr.count { it.t.epochSecond in x..y }} cu Health Connect\n")
    }
    val merged = mergeSleeps(c.sleeps)
    sb.append("ultima mostră de la brățară: ${c.last?.let { iso(it, z) } ?: "niciuna"}\n")
    var d = from
    while (!d.isAfter(today)) {
        val (d0, d1) = dayBounds(d, z)
        val o = computeDay(d, inp, merged, minOf(now, c.last ?: now)).json; val p = o.getJSONObject("pasi")
        sb.append("\n$d · purtare ${o.getInt("purtat")}% (${o.getString("status")})\n")
        sb.append("  SUMMIT ${p.getLong("total")} | Mi Fitness ${c.daily[d] ?: "—"} | doar brățara ${dayTotal(c.band, d, z)} | doar telefonul ${dayTotal(c.phone, d, z)} | pedometru Android ${stepBins(hcPhone, d0, d1, 60).second.sum()}\n")
        sb.append("  reguli: ${STEP_RULES.joinToString { r -> "$r ${dayTotal(mergeSteps(c.band, c.phone, r), d, z)}" }}\n")
        sb.append("  puls: ${c.hr.count { it.t >= d0 && it.t < d1 }} · SpO2: ${c.spo2.count { it.t >= d0 && it.t < d1 }} · ${o.optJSONObject("puls") ?: "fără puls"}\n")
        val n = sleepFor(d, merged, z)
        sb.append("  somn: ${n.night?.let { "${hm(it.start, z)}–${hm(it.end, z)}, ${it.stages.size} faze" } ?: "—"}${if (n.naps.isNotEmpty()) " + ${n.naps.size} de zi" else ""}\n")
        d = d.plusDays(1)
    }
    return sb.toString()
}
