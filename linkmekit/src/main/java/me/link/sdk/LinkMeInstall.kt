package me.link.sdk

import android.content.Context
import android.util.AtomicFile
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A single native first-run owner, also used by the cross-platform adapters.
 * Discovery runs independently of the Activity intent and never changes navigation. */
object LinkMeInstall {
    private val serial = ScheduledThreadPoolExecutor(1) { Thread(it, "linkme-install").apply { isDaemon = true } }
    private val io = RequestScope()
    private val routing by lazy { RequestScope() }

    /** React Native adapters can share the native read without enabling analytics. */
    @JvmStatic
    fun readPlayReferrer(context: Context, callback: android.webkit.ValueCallback<String?>) {
        routing.submit(6000, { PlayReferrer.read(context)?.referrer }) { value, _ ->
            callback.onReceiveValue(value)
        }
    }
    private var file: AtomicFile? = null
    private var state = JSONObject()
    private var generation = 0L
    private var launch: Long? = null
    private var launchClassification: Pair<String, String>? = null
    private var scope: String? = null
    private const val DAY = 86400000L
    // Process-local diagnostic only. No raw referrer, package or timestamps.
    enum class PlayStatus { NOT_REQUESTED, NOT_PLAY, UNAVAILABLE, INVALID_SEQUENCE, MISSING, READY, REJECTED, REDEEMED }
    @Volatile var playStatus = PlayStatus.NOT_REQUESTED
        private set
    private data class Discovery(val status: PlayStatus, val evidence: JSONObject? = null)
    private data class Reply(val status: Int, val receipt: String?, val delay: Long)

    @JvmStatic
    fun configure(context: Context, options: Map<String, String>) {
        val started = System.currentTimeMillis()
        val config = options.toMap()
        val app = context.applicationContext ?: context
        serial.execute {
            runCatching {
                val id = config["appId"]?.takeIf { it.isNotBlank() } ?: return@execute
                val name = MessageDigest.getInstance("SHA-256")
                    .digest(listOf(id, config["environmentId"].orEmpty(), app.packageName).joinToString("|").toByteArray())
                    .joinToString("") { "%02x".format(it) }
                generation++
                io.cancelAll()
                if (scope != name) {
                    if (scope != null) purge()
                    scope = null
                    playStatus = PlayStatus.NOT_REQUESTED
                    val store = AtomicFile(File(app.noBackupFilesDir, "linkme-$name.json"))
                    state = try { JSONObject(String(store.readFully())) } catch (_: java.io.FileNotFoundException) {
                        launch = started
                        JSONObject()
                    }
                    file = store
                    scope = name
                }
                // A later consent update may omit the host's first-run signal.
                // Retain it for this launch only and write nothing until granted.
                val lifecycle = config["lifecycle"]
                if (launch != null && lifecycle != null && (launchClassification == null || lifecycle != "fresh") &&
                    lifecycle in setOf("fresh","returning","reinstall","restore","reset") &&
                    (config["basis"] ?: "host") in setOf("marker","host")) {
                    launchClassification = lifecycle to (config["basis"] ?: "host")
                }
                when (config["consent"]) {
                    "unknown" -> { if (launch != null) persist(); return@execute }
                    "granted" -> Unit
                    else -> { PlayReferrer.forgetEvidence(); playStatus = PlayStatus.NOT_REQUESTED; purge(); return@execute }
                }
                if (config["ingestionKey"].isNullOrBlank() || URL(config.getValue("baseUrl")).protocol != "https") {
                    purge()
                    return@execute
                }
                launch?.let {
                    val (classification, basis) = launchClassification ?: ("unknown" to "unknown")
                    state = JSONObject().put("opened", it).put("id", UUID.randomUUID().toString())
                        .put("event", UUID.randomUUID().toString()).put("redemption", UUID.randomUUID().toString())
                        .put("evidenceEvent", UUID.randomUUID().toString()).put("sdkVersion", VERSION)
                        .put("lifecycle", classification).put("basis", basis)
                        .put("discover", classification in setOf("fresh","unknown") && !config["appKey"].isNullOrBlank())
                    persist()
                    launchClassification = null
                    launch = null
                }
                advance(app, config, generation)
            }
        }
    }

    private fun purge() {
        state = JSONObject()
        launch = null
        launchClassification = null
        persist()
    }
    private fun persist() {
        val store = file ?: return
        val stream = store.startWrite()
        try {
            stream.write(state.toString().toByteArray())
            store.finishWrite(stream)
        } catch (error: Exception) {
            store.failWrite(stream)
            throw error
        }
    }

    internal fun sequence(click: Long, begin: Long, opened: Long): Boolean =
        click > 0 && begin >= click && begin <= opened + 300000

    internal fun playInstall(installer: String?, firstInstall: Long, begin: Long, opened: Long): Boolean =
        installer == "com.android.vending" && firstInstall > 0 && begin > 0 &&
            begin <= firstInstall + 300000 && firstInstall <= opened + 300000

    @Suppress("DEPRECATION")
    private fun discover(context: Context, opened: Long, cancel: RequestScope.Cancellation): Discovery {
        val manager = context.packageManager
        val installer = if (Build.VERSION.SDK_INT >= 30)
            manager.getInstallSourceInfo(context.packageName).installingPackageName
        else manager.getInstallerPackageName(context.packageName)
        if (installer != "com.android.vending") return Discovery(PlayStatus.NOT_PLAY)
        val installed = manager.getPackageInfo(context.packageName, 0).firstInstallTime
        val data = PlayReferrer.read(context) ?: return Discovery(PlayStatus.UNAVAILABLE)
        cancel.check()
        val ref = data.referrer ?: return Discovery(PlayStatus.MISSING)
        val times = data.times ?: return Discovery(PlayStatus.INVALID_SEQUENCE)
        val click = times.click
        val begin = times.begin
        val serverClick = times.serverClick
        val serverBegin = times.serverBegin
        val preferredClick = serverClick.takeIf { it > 0 } ?: click
        val preferredBegin = serverBegin.takeIf { it > 0 } ?: begin
        if (!sequence(preferredClick, preferredBegin, opened) || (click > 0 && begin > 0 && click > begin) ||
            !playInstall(installer, installed, preferredBegin, opened)) return Discovery(PlayStatus.INVALID_SEQUENCE)
        val evidence = JSONObject().put("method","play").put("source","play_api").put("appIdentifier",context.packageName)
            .put("installerPackage",installer)
            .put("referrer",ref).put("playClickMs",preferredClick).put("playBeginMs",preferredBegin)
            .put("deviceClickMs",click).put("deviceBeginMs",begin)
            .put("serverClickMs",serverClick).put("serverBeginMs",serverBegin)
            .put("installVersion",times.version)
        return Discovery(PlayStatus.READY, evidence)
    }

    private const val VERSION = "0.3.0"

    // Host-classified fresh launches must survive even when Play redemption
    // fails. Unknown lifecycle still needs a validated receipt to become fresh.
    internal fun sendFirstSeparately(record: JSONObject): Boolean =
        record.has("evidenceEvent") && record.has("play") &&
            record.optString("lifecycle") == "fresh" && !record.optBoolean("firstSent")

    internal fun measurementBody(record: JSONObject, packageName: String, environment: String?): JSONObject {
        val evidence = record.optBoolean("firstSent")
        val body = JSONObject().put("kind", if (evidence) "evidence" else "first_open").put("schemaVersion",1)
            .put("appIdentifier", packageName).put("platform","android").put("sdk","LinkMeKit")
            .put("sdkVersion",record.optString("sdkVersion", VERSION))
            .put("eventId",record.getString(if (evidence) "evidenceEvent" else "event"))
            .put("installationId",record.getString("id")).put("environmentId",environment)
            .put("consent",JSONObject().put("analytics","granted"))
        if (evidence) return body.put("receipt",record.getString("receipt"))
        val utc = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return body.put("basis",record.getString("basis")).put("lifecycle",record.getString("lifecycle"))
            .put("receipt",record.opt("receipt")).put("occurredAt",utc.format(Date(record.getLong("opened"))))
    }

    private fun advance(context: Context, config: Map<String,String>, epoch: Long) {
        if (generation != epoch || !state.has("opened") || state.optBoolean("done")) return
        val now = System.currentTimeMillis()
        val opened = state.getLong("opened")
        if (now - opened >= DAY) { purge(); return }
        val remaining = state.optLong("next") - now
        if (remaining > 0) {
            serial.schedule({ advance(context, config, epoch) }, minOf(remaining, DAY), TimeUnit.MILLISECONDS)
            return
        }
        if (state.optBoolean("discover")) {
            io.submit(6000, { discover(context, opened, it) }) { info,error ->
                serial.execute {
                    if (generation != epoch) return@execute
                    val temporary = error is java.io.IOException || error is java.util.concurrent.TimeoutException ||
                        error is android.os.RemoteException
                    if (temporary && !state.optBoolean("retried")) {
                        state.put("retried",true).put("next",System.currentTimeMillis()+2000)
                    } else {
                        state.put("discover",false)
                        playStatus = info?.status ?: PlayStatus.UNAVAILABLE
                        info?.evidence?.let { state.put("play", it.put("redemptionId", state.getString("redemption"))) }
                    }
                    persist()
                    advance(context,config,epoch)
                }
            }
            return
        }
        val separate = sendFirstSeparately(state)
        val play = if (separate) null else state.optJSONObject("play")
        if (play == null && state.optBoolean("firstSent") && !state.has("receipt")) { purge(); return }
        val key = if (play != null) "appKey" else "ingestionKey"
        val path = if (play != null) "install-handoff" else "install-attribution"
        val body = (play ?: measurementBody(state, context.packageName, config["environmentId"])).toString()
        io.submit(15000, { cancel ->
            val url = URL(config.getValue("baseUrl").trimEnd('/') + "/api/$path/v1")
            val http = url.openConnection() as HttpURLConnection
            cancel.onCleanup { http.disconnect() }
            http.instanceFollowRedirects = false
            http.connectTimeout = 10000
            http.readTimeout = 10000
            http.requestMethod = "POST"
            http.setRequestProperty("Content-Type","application/json")
            http.setRequestProperty("x-app-id",config.getValue("appId"))
            http.setRequestProperty("x-api-key",config.getValue(key))
            http.doOutput = true
            http.outputStream.use { it.write(body.toByteArray()) }
            val status = http.responseCode
            val receipt = if (status == 200 && play != null)
                JSONObject(http.inputStream.bufferedReader().use { it.readText() }).getString("receipt") else null
            Reply(status,receipt,http.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(0,86400) ?: 0L)
        }) { reply,_ ->
            serial.execute {
                if (generation != epoch) return@execute
                if (reply == null || reply.status in setOf(408,429) || reply.status >= 500) {
                    val attempt = minOf(state.optInt("attempt")+1,12)
                    val seconds = maxOf(reply?.delay ?: 0,minOf(3600L,1L shl attempt))
                    state.put("attempt",attempt).put("next",System.currentTimeMillis()+seconds*1000)
                } else if (separate && reply.status == 202) {
                    state.put("firstSent",true).remove("attempt")
                    state.remove("next")
                } else if (play != null) {
                    state.remove("play")
                    state.remove("attempt")
                    state.remove("next")
                    playStatus = if (reply.receipt == null) PlayStatus.REJECTED else PlayStatus.REDEEMED
                    if (reply.receipt != null) {
                        state.put("receipt",reply.receipt)
                        if (state.getString("lifecycle") == "unknown") state.put("lifecycle","fresh").put("basis","play")
                    }
                } else {
                    purge()
                    return@execute
                }
                persist()
                advance(context,config,epoch)
            }
        }
    }
}
