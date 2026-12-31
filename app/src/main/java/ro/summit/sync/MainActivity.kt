package ro.summit.sync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDate

class MainActivity : ComponentActivity() {
    private lateinit var out: TextView
    private var report = ""
    private var pending: ImportReq? = null

    private val askPerms = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) { g ->
        val p = pending
        if (p != null) runImport(p) else { out.text = "Permisiuni acordate: ${g.size}/${ALL_PERMS.size}\n"; diag() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(b.left + 24, b.top + 16, b.right + 24, b.bottom + 16); ins
        }
        fun btn(label: String, f: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { f() } }
        root.addView(TextView(this).apply { text = "Summit Sync ${BuildConfigInfo.version(this@MainActivity)}"; textSize = 20f; setTypeface(null, Typeface.BOLD) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("Diagnostic") { pending = null; diag() })
        row.addView(btn("Ultimul import") { report = runCatching { File(filesDir, "ultim.json").readText() }.getOrDefault("Niciun import încă."); out.text = report })
        row.addView(btn("Copiază") { copy() })
        row.addView(btn("Trimite") { share() })
        root.addView(row)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row2.addView(btn("Pași: instantaneu") { snap() })
        row2.addView(btn("Pași: raport") { report = stepReport(this); out.text = report })
        row2.addView(btn("Pași: șterge") { stepReset(this); out.text = "Instantaneele au fost șterse." })
        row2.addView(btn("Alarme") { report = alarmLogText(this); out.text = report })
        root.addView(row2)
        val row3 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row3.addView(btn("Conectează Xiaomi") { xiaomiConnect() })
        row3.addView(btn("Test cloud") { xiaomiTest() })
        row3.addView(btn("Deconectează") { XiaomiStore.clear(this); out.text = "Cheia Xiaomi a fost ștearsă de pe telefon. Importul revine la Health Connect." })
        root.addView(row3)
        root.addView(btn("Deschide Health Connect") { openHealthConnect() })
        out = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setTextIsSelectable(true) }
        root.addView(ScrollView(this).apply { addView(out) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        runCatching { logNextAlarm(this, "deschis") }
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) { out.text = "Health Connect nu e disponibil pe acest telefon."; return }
        if (!handle(intent)) out.text = "Deschide Summit Sync din Summit Building (butonul de pe Azi), sau apasă Diagnostic."
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); handle(intent) }

    private fun handle(i: Intent?): Boolean {
        val u = i?.data ?: return false
        if (u.scheme != "summitsync" || u.host != "import") return false
        val r = parseImport({ u.getQueryParameter(it) }, LocalDate.now())
        if (r == null) { out.text = "Cerere de import invalidă (adresă de întoarcere necunoscută sau zile greșite)."; return true }
        pending = r
        lifecycleScope.launch {
            val g = HealthConnectClient.getOrCreate(this@MainActivity).permissionController.getGrantedPermissions()
            if (!g.containsAll(NEEDED)) askPerms.launch(ALL_PERMS) else runImport(r)
        }
        return true
    }

    private fun runImport(r: ImportReq) {
        pending = null
        val cloud = XiaomiStore.exists(this)
        out.text = if (cloud) "Citesc din cloudul Xiaomi…" else "Citesc din Health Connect…"
        lifecycleScope.launch {
            val json = try {
                // conectat la Xiaomi = doar cloudul. La eroare nu trecem pe Health Connect: ar scrie zile „nepurtat” peste cele bune.
                val inp = if (cloud) loadCloudInput(this@MainActivity, XiaomiStore.load(this@MainActivity) ?: throw XiaomiError("Cheia Xiaomi nu mai poate fi citită.", auth = true), r.req).first
                    else loadInput(this@MainActivity, r.req)
                buildResult(inp, r.req, r.cod).also { res ->
                    res.put("sursa", if (cloud) "cloud" else "hc")
                    // următoarea alarmă din telefon (fără permisiuni): propunere pentru „prima alarmă” în card
                    getSystemService(android.app.AlarmManager::class.java)?.nextAlarmClock?.let { a ->
                        val next = realAlarm(readAlarmLog(this@MainActivity), java.time.Instant.ofEpochMilli(a.triggerTime))
                        res.put("alarma", hm(next, java.time.ZoneId.systemDefault()))
                    }
                }.toString()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                val why = if (e is XiaomiError) "${e.message}${if (e.auth) " Deschide Summit Sync și apasă „Conectează Xiaomi”." else " Reîncearcă."}"
                    else if (cloud && e is java.io.IOException) "Nu ajung la cloudul Xiaomi. Verifică internetul și reîncearcă."
                    else "Eroare la citire: ${e.javaClass.simpleName} ${e.message}"
                org.json.JSONObject().put("v", 1).put("cod", r.cod).put("verdict", "rosu")
                    .put("verificari", org.json.JSONObject().put("V0", why))
                    .put("intrebari", org.json.JSONArray()).toString()
            }
            runCatching { File(filesDir, "ultim.json").writeText(json) }
            out.text = "Citesc… ✓"
            val back = Intent(Intent.ACTION_VIEW, Uri.parse(r.ret + "#hc=" + r.cod + "." + pack(json))).addCategory(Intent.CATEGORY_BROWSABLE)
            startActivity(back)
            finish()
        }
    }

    private fun diag() {
        out.text = "Citesc…\n"
        lifecycleScope.launch {
            val g = HealthConnectClient.getOrCreate(this@MainActivity).permissionController.getGrantedPermissions()
            if (!g.containsAll(NEEDED)) { askPerms.launch(ALL_PERMS); return@launch }
            report = try { runDiagnostic(this@MainActivity) } catch (e: Exception) { "EROARE: ${e.javaClass.simpleName}: ${e.message}\n${e.stackTrace.take(6).joinToString("\n")}" }
            out.text = report
        }
    }

    private var xiaomiJob: Job? = null

    /** Parola se scrie doar pe pagina Xiaomi, în browser; aici ajunge numai cheia de sesiune. */
    private fun xiaomiConnect() {
        xiaomiJob?.cancel()
        out.text = "Pornesc conectarea…"
        xiaomiJob = lifecycleScope.launch {
            try {
                val ch = Xiaomi.startLogin()
                // linkul se poate deschide și pe alt ecran, dacă browserul telefonului nu merge
                report = ch.loginUrl
                out.text = "Aprobă conectarea pe pagina Xiaomi, apoi revino aici. Aștept 5 minute.\n\nDacă pagina nu merge pe telefon: „Copiază” și deschide linkul pe PC, cu Summit Sync lăsat pe ecran. Nu trimite linkul nimănui."
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ch.loginUrl))) }
                val s = Xiaomi.waitLogin(ch)
                XiaomiStore.save(this@MainActivity, s)
                report = ""
                out.text = "Conectat (server ${s.region}). Importul din Summit Building folosește acum cloudul. „Test cloud” arată datele."
            } catch (e: CancellationException) { throw e } catch (e: XiaomiError) {
                report = ""; out.text = e.message
                e.confirmUrl?.let { u -> out.append("\nConfirmă pe pagina deschisă, apoi apasă din nou „Conectează Xiaomi”."); runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u))) } }
            } catch (e: Exception) { report = ""; out.text = "Conectarea nu a reușit (${e.javaClass.simpleName}). Verifică internetul." }
        }
    }

    private fun xiaomiTest() {
        val s = XiaomiStore.load(this)
        if (s == null) { out.text = "Apasă întâi „Conectează Xiaomi”."; return }
        xiaomiJob?.cancel()
        out.text = "Citesc din cloudul Xiaomi… (poate dura un minut)"
        xiaomiJob = lifecycleScope.launch {
            report = try { cloudReport(this@MainActivity, s) } catch (e: CancellationException) { throw e }
                catch (e: XiaomiError) { (e.message ?: "Eroare") + if (e.auth) "\nApasă „Conectează Xiaomi”." else "" }
                catch (e: Exception) { "EROARE: ${e.javaClass.simpleName}" }
            out.text = report
        }
    }

    private fun snap() {
        out.text = "Citesc pașii…"
        lifecycleScope.launch {
            out.text = try { stepSnapshot(this@MainActivity) } catch (e: Exception) { "EROARE: ${e.javaClass.simpleName}: ${e.message}" }
            report = stepReport(this@MainActivity)
        }
    }

    /** Setările Health Connect (permisiuni, surse, date). Pe Android 14+ HC e în sistem; pe 11–13 e aplicația din Play,
     *  iar dacă lipsește, deschidem pagina ei din Magazin Play. */
    private fun openHealthConnect() {
        val hcPkg = "com.google.android.apps.healthdata"
        val tries = listOf(
            Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS),
            Intent("android.health.connect.action.HEALTH_HOME_SETTINGS"),
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$hcPkg")),
            Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$hcPkg")),
        )
        for (i in tries) if (runCatching { startActivity(i) }.isSuccess) return
        Toast.makeText(this, "Nu pot deschide Health Connect", Toast.LENGTH_SHORT).show()
    }

    private fun copy() {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Summit Sync", report))
        Toast.makeText(this, "Copiat", Toast.LENGTH_SHORT).show()
    }

    private fun share() {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, report) }, "Trimite"))
    }
}
