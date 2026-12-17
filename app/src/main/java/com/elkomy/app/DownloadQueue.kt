package com.elkomy.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/**
 * ---------- أسماء التحميل: رقم الموسم/الحلقة ----------
 * الصفحة بتبعت الاسم كده:  "S01E05 - اسم المسلسل [1080p]"
 * والدوال دي بتفصل الرقم عن الاسم عشان الشاشة تعرضه كشارة واضحة.
 */
private val EP_SE = listOf(
    Regex("(?i)\\bS(\\d{1,2})\\s?E(\\d{1,3})\\b"),
    Regex("(?i)\\b(\\d{1,2})x(\\d{2,3})\\b")
)
private val EP_ONLY = listOf(
    Regex("(?i)\\bEp(?:isode)?[\\s._-]?(\\d{1,3})\\b"),
    Regex("(?:الحلقة|الحلقه|حلقة|حلقه)\\s*(\\d{1,3})"),
    Regex("(?i)\\bE(\\d{2,3})\\b")
)
private val SEASON_RES = listOf(
    Regex("(?i)\\bSeason[\\s._-]?(\\d{1,2})\\b"),
    Regex("(?:الموسم|موسم)\\s*(\\d{1,2})"),
    Regex("\\[\\s*م\\s*(\\d{1,2})\\s*\\]")
)
private val EXT_RE = Regex("(?i)\\.(mkv|mp4|avi|ts|m4v|mov|webm)$")
private val TECH_RE = Regex("(?i)\\[\\s*(?:\\d{3,4}p|4k|h\\.?26[45]|x26[45]|hevc|web-?dl|web-?rip|blu-?ray)\\s*\\]")
private val Q_RE = Regex("(?i)\\b(2160p|4k|1080p|720p|480p)\\b")

/** (الموسم، الحلقة) أو null لو فيلم أو الاسم مفيهوش رقم — بيفهم S01E05 / 1x05 / Episode 5 / الحلقة 5 / [م1] */
fun dlEp(name: String): Pair<Int, Int>? {
    for (r in EP_SE) {
        val m = r.find(name) ?: continue
        return Pair(m.groupValues[1].toInt(), m.groupValues[2].toInt())
    }
    for (r in EP_ONLY) {
        val m = r.find(name) ?: continue
        var season = 1
        for (sr in SEASON_RES) { val sm = sr.find(name); if (sm != null) { season = sm.groupValues[1].toInt(); break } }
        return Pair(season, m.groupValues[1].toInt())
    }
    return null
}

/** الجودة (1080p...) أو null */
fun dlQuality(name: String): String? = Q_RE.find(name)?.value?.uppercase()?.replace("2160P", "4K")

/** الاسم من غير رقم الحلقة ولا الامتداد ولا وسوم الجودة */
fun dlTitle(name: String): String {
    var s = EXT_RE.replace(name.trim(), "")
    val hasEp = dlEp(name) != null
    for (r in EP_SE) s = r.replace(s, " ")
    for (r in EP_ONLY) s = r.replace(s, " ")
    if (hasEp) for (r in SEASON_RES) s = r.replace(s, " ")
    s = TECH_RE.replace(s, " ")
    s = s.replace(Regex("\\s{2,}"), " ")
    s = s.replace(Regex("^[\\s\\-–·._]+|[\\s\\-–·._]+$"), "")
    return s.ifBlank { name }
}

/** رقم الحلقة للتحميل: من الاسم، وإلا اللي اتعرف من الرابط/اسم الملف الفعلي */
fun dlEpOf(i: DownloadQueue.Item): Pair<Int, Int>? = dlEp(i.name) ?: i.ep

/** "الموسم 1 · الحلقة 5" أو null */
fun dlEpLabelOf(i: DownloadQueue.Item): String? = dlEpOf(i)?.let { "الموسم ${it.first} · الحلقة ${it.second}" }

/** اسم مختصر للإشعارات والمشغّل: "S01E05 · اسم المسلسل" */
fun dlShortI(i: DownloadQueue.Item): String {
    val ep = dlEpOf(i) ?: return dlTitle(i.name)
    return String.format(java.util.Locale.US, "S%02dE%02d", ep.first, ep.second) + " · " + dlTitle(i.name)
}

/** "منذ ..." للمكتمل */
fun dlAgo(t: Long): String {
    if (t <= 0) return ""
    val s = (System.currentTimeMillis() - t) / 1000
    return when {
        s < 60 -> "دلوقتي"
        s < 3600 -> "من ${s / 60} د"
        s < 86400 -> "من ${s / 3600} س"
        else -> "من ${s / 86400} يوم"
    }
}

/** اسم الملف الحقيقي من الهيدر أو الرابط */
private fun dlFileNameOf(c: HttpURLConnection?, url: String): String {
    try {
        val cd = c?.getHeaderField("Content-Disposition")
        if (cd != null) {
            val m = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)", RegexOption.IGNORE_CASE).find(cd)
            if (m != null) return Uri.decode(m.groupValues[1].trim())
        }
    } catch (_: Throwable) {}
    return dlUrlName(url)
}
private fun dlUrlName(url: String): String = try { Uri.decode(Uri.parse(url).lastPathSegment ?: "") } catch (_: Throwable) { "" }

/** رقم عملية yt-dlp لكل تحميل (عشان نقدر نوقفها/نلغيها) */
private fun ytPid(i: DownloadQueue.Item): String = "dl" + i.id
private fun ytKill(i: DownloadQueue.Item) {
    try { YoutubeDL.getInstance().destroyProcessById(ytPid(i)) } catch (_: Throwable) {}
}

/**
 * طابور التحميل: ملف ورا ملف تلقائي (واحد بس بيتحمّل في نفس الوقت).
 * الاستخدام من أي مكان:  DownloadQueue.enqueue(context, url, "اسم.mkv")
 */
object DownloadQueue {
    enum class State { QUEUED, RUNNING, DONE, FAILED, CANCELED }

    class Item(val id: Long, @Volatile var url: String, @Volatile var name: String, @Volatile var batch: Int) {
        @Volatile var src = ""                 // وصف بيستخدمه التطبيق يجدّد الرابط لو انتهى (debrid)
        @Volatile var partUri: String? = null   // الملف الناقص اللي بنكمّل عليه
        @Volatile var chunk = 0L
        @Volatile var gots: LongArray? = null   // اللي اتحمّل من كل جزء
        @Volatile var newUrl: String? = null
        @Volatile var refreshErr: String? = null
        @Volatile var note = ""
        @Volatile var state = State.QUEUED
        @Volatile var done = 0L
        @Volatile var acc = 0L                  // اللي اتحسب في إحصائيات الاستخدام
        @Volatile var total = 0L
        @Volatile var speed = 0L
        @Volatile var error = ""
        @Volatile var uri: String? = null
        @Volatile var cancel = false
        @Volatile var paused = false
        @Volatile var conns = 0
        @Volatile var segs = IntArray(0)
        @Volatile var ep: Pair<Int, Int>? = null   // الموسم/الحلقة لو اتعرفوا من الرابط أو اسم الملف الحقيقي
        @Volatile var fname = ""                  // اسم الملف الحقيقي من السيرفر
        @Volatile var ytdl = false                 // التحميل بمحرك yt-dlp (مواقع الفيديو)
        @Volatile var fmt = ""                    // اختيار الصيغة/الجودة بتاع yt-dlp (-f)، فاضي = الافتراضي
        @Volatile var audio = ""                  // لو مش فاضي: صوت بس بالصيغة دي (mp3 / m4a / opus)
        @Volatile var autoName = false            // الاسم لسه الرابط: هيتبدّل باسم الفيديو الحقيقي
        @Volatile var tmpDir: String? = null      // مجلد الملفات المؤقتة (فيه الجزء الناقص للاستكمال)
        @Volatile var ts = 0L                      // وقت الإضافة
        @Volatile var fin = 0L                     // وقت الاكتمال
    }

    val items = CopyOnWriteArrayList<Item>()

    // ---------- عدّاد التحميل الفعلي (بيتبعت للصفحة وبعدين للسيرفر لإحصائيات العضو) ----------
    private val pendBytes = AtomicLong(0)
    @Volatile private var lastFlush = 0L

    /** بيضيف اللي اتحمّل من آخر مرة للعدّاد، وبيبعته للصفحة كل 20 ثانية تقريبًا (أو فورًا لو force) */
    fun account(item: Item, force: Boolean = false) {
        val d = item.done - item.acc
        if (d > 0) pendBytes.addAndGet(d)
        item.acc = item.done            // لو التحميل بدأ من الأول (done صغير) بنعيد الضبط من غير ما نخصم
        val now = System.currentTimeMillis()
        if (force || now - lastFlush > 20_000) flushUsage()
    }

    fun flushUsage() {
        lastFlush = System.currentTimeMillis()
        val n = pendBytes.get()
        if (n <= 0) return
        val act = MainActivity.inst ?: return          // الصفحة مش مفتوحة: العدّاد بيفضل محفوظ لحد ما تفتح
        if (!pendBytes.compareAndSet(n, 0)) return
        act.runOnUiThread { act.web.evaluateJavascript("window.nativeDlBytes&&nativeDlBytes($n)", null) }
    }
    private val seq = AtomicLong(1)
    @Volatile private var batch = 0

    private var app: Context? = null
    @Volatile var conns = 8

    /** بيرجّع قايمة التحميلات اللي اتحمّلت قبل كده (عشان تفضل ظاهرة وتتشغّل من مشغّل التطبيق) */
    @Synchronized fun load(ctx: Context) {
        if (app != null) return
        val a = ctx.applicationContext
        app = a
        conns = a.getSharedPreferences("dlq", Context.MODE_PRIVATE).getInt("conns", 8)
        try {
            val arr = JSONArray(a.getSharedPreferences("dlq", Context.MODE_PRIVATE).getString("items", "[]"))
            var mx = 0L
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val it = Item(o.getLong("id"), o.getString("url"), o.getString("name"), 0)
                it.total = o.optLong("total"); it.done = o.optLong("done"); it.acc = it.done
                it.uri = o.optString("uri").ifEmpty { null }
                it.src = o.optString("src")
                it.ytdl = o.optBoolean("ytdl"); it.fmt = o.optString("fmt"); it.audio = o.optString("audio")
                it.autoName = o.optBoolean("auto"); it.tmpDir = o.optString("tmp").ifEmpty { null }
                it.fname = o.optString("fname"); it.ts = o.optLong("ts"); it.fin = o.optLong("fin")
                if (o.has("es") && o.has("ee")) it.ep = Pair(o.getInt("es"), o.getInt("ee"))
                val st = State.valueOf(o.optString("state", "FAILED"))
                if (st == State.DONE) {
                    if (!exists(a, it.uri)) continue
                    it.state = State.DONE
                } else {
                    it.state = State.FAILED
                    val part = o.optString("part").ifEmpty { null }
                    val ga = o.optJSONArray("gots")
                    if (part != null && ga != null && ga.length() > 0 && it.total > 0 && exists(a, part)) {
                        it.partUri = part
                        it.chunk = o.optLong("chunk")
                        it.gots = LongArray(ga.length()) { idx -> ga.getLong(idx) }
                        it.done = it.gots!!.sum()
                        it.error = "اتقطع — دوس ▶ تكمّل من نفس المكان"
                    } else { it.done = 0; it.error = "اتقطع (التطبيق اتقفل)" }
                }
                if (it.ytdl && it.state != State.DONE) {
                    it.done = 0; it.partUri = null; it.gots = null
                    val d = it.tmpDir
                    it.error = if (d != null && File(d).exists()) "اتقطع — دوس ▶ تكمّل من نفس المكان" else "اتقطع (التطبيق اتقفل)"
                }
                items.add(it); mx = maxOf(mx, it.id)
            }
            seq.set(mx + 1)
        } catch (_: Throwable) {}
    }

    fun saveConns(n: Int) {
        conns = n
        app?.getSharedPreferences("dlq", Context.MODE_PRIVATE)?.edit()?.putInt("conns", n)?.apply()
    }

    fun togglePause(item: Item) {
        if (item.state != State.RUNNING) return
        if (item.ytdl) {
            // yt-dlp: الإيقاف = نقفل العملية ونسيب الملفات المؤقتة، وزرار ▶ بيكمّل من نفس المكان
            item.paused = true
            ytKill(item)
        } else item.paused = !item.paused
    }

    fun activeCount() = items.count { it.state == State.QUEUED || it.state == State.RUNNING }

    private fun exists(c: Context, u: String?): Boolean {
        if (u == null) return false
        return try {
            if (u.startsWith("file:")) File(Uri.parse(u).path ?: return false).exists()
            else { c.contentResolver.openAssetFileDescriptor(Uri.parse(u), "r")?.use { true } ?: false }
        } catch (_: Throwable) { false }
    }

    fun save() {
        val a = app ?: return
        try {
            val arr = JSONArray()
            items.forEach {
                arr.put(JSONObject().put("id", it.id).put("url", it.url).put("name", it.name)
                    .put("state", it.state.name).put("total", it.total).put("done", it.done).put("uri", it.uri ?: "")
                    .put("src", it.src).put("part", it.partUri ?: "").put("chunk", it.chunk)
                    .put("fname", it.fname).put("ts", it.ts).put("fin", it.fin)
                    .put("ytdl", it.ytdl).put("fmt", it.fmt).put("audio", it.audio)
                    .put("auto", it.autoName).put("tmp", it.tmpDir ?: "")
                    .apply { it.ep?.let { e -> put("es", e.first).put("ee", e.second) } }
                    .put("gots", JSONArray((it.gots ?: LongArray(0)).toList())))
            }
            a.getSharedPreferences("dlq", Context.MODE_PRIVATE).edit().putString("items", arr.toString()).apply()
        } catch (_: Throwable) {}
    }

    /** بيحذف الملف نفسه من الجهاز وبعدين من القايمة */
    fun deleteFile(ctx: Context, item: Item) {
        try {
            val u = item.uri
            if (u != null) {
                if (u.startsWith("file:")) File(Uri.parse(u).path ?: "").delete()
                else ctx.contentResolver.delete(Uri.parse(u), null, null)
            }
        } catch (_: Throwable) {}
        remove(item)
    }

    private fun busy() = items.any { it.state == State.QUEUED || it.state == State.RUNNING }

    fun enqueue(ctx: Context, url: String, name: String, src: String = ""): Item {
        val item: Item
        synchronized(this) {
            val ep = dlEp(name)
            // نفس الرابط، أو نفس الحلقة (نفس الاسم بالرقم) لسه في الطابور: منكرّرهاش
            val same = items.firstOrNull {
                (it.state == State.QUEUED || it.state == State.RUNNING) && (it.url == url || (ep != null && it.name == name))
            }
            if (same != null) return same
            if (!busy()) batch++
            item = Item(seq.getAndIncrement(), url, name, batch)
            item.src = src
            item.ts = System.currentTimeMillis()
            item.ep = dlEp(name) ?: dlEp(dlUrlName(url))
            items.add(item)
        }
        save()
        start(ctx)
        return item
    }

    /**
     * تحميل من أي موقع فيديو/صوت بمحرك yt-dlp (يوتيوب وغيره).
     * title فاضي = الاسم الحقيقي بيتجاب لوحده. fmt = اختيار yt-dlp للجودة (فاضي = الأفضل، MP4 لو متاح).
     * audio = "mp3" أو "m4a" أو "opus" لتحميل الصوت بس.
     */
    fun enqueueYtdl(ctx: Context, url: String, title: String = "", fmt: String = "", audio: String = ""): Item {
        val item: Item
        synchronized(this) {
            val same = items.firstOrNull {
                (it.state == State.QUEUED || it.state == State.RUNNING) && it.url == url && it.fmt == fmt && it.audio == audio
            }
            if (same != null) return same
            if (!busy()) batch++
            val nm = title.trim().ifEmpty { url }
            item = Item(seq.getAndIncrement(), url, nm, batch)
            item.ytdl = true
            item.fmt = fmt
            item.audio = audio
            item.autoName = title.isBlank()
            item.ts = System.currentTimeMillis()
            item.ep = dlEp(nm)
            items.add(item)
        }
        save()
        start(ctx)
        return item
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        ContextCompat.startForegroundService(app, Intent(app, DownloadService::class.java))
    }

    fun cancel(item: Item) {
        if (item.state == State.RUNNING) { item.cancel = true; if (item.ytdl) ytKill(item) }
        else if (item.state == State.QUEUED) item.state = State.CANCELED
    }

    fun retry(ctx: Context, item: Item) {
        if (item.state != State.FAILED && item.state != State.CANCELED) return
        synchronized(this) {
            if (!busy()) batch++
            item.batch = batch
            item.cancel = false; item.paused = false
            if (!canResume(item)) { item.done = 0; item.total = 0 }
            item.speed = 0; item.error = ""; item.note = ""
            item.state = State.QUEUED
        }
        save()
        start(ctx)
    }

    fun canResume(item: Item) = item.partUri != null && item.gots != null && item.chunk > 0 && item.total > 0

    /** بيمسح الملف الناقص من الجهاز */
    fun dropPartial(item: Item) {
        item.tmpDir?.let { d -> try { File(d).deleteRecursively() } catch (_: Throwable) {}; item.tmpDir = null }
        val u = item.partUri ?: return
        item.partUri = null; item.gots = null; item.chunk = 0
        val a = app ?: return
        try {
            if (u.startsWith("file:")) File(Uri.parse(u).path ?: "").delete()
            else a.contentResolver.delete(Uri.parse(u), null, null)
        } catch (_: Throwable) {}
    }

    fun setLink(id: Long, u: String) { items.firstOrNull { it.id == id }?.newUrl = u }
    fun refreshFail(id: Long, m: String) { items.firstOrNull { it.id == id }?.refreshErr = m }

    // ---------- تجديد الرابط من الأصل: شغّال حتى لو التطبيق مقفول ----------
    private val mainH = Handler(Looper.getMainLooper())
    private val hwLock = Any()
    @Volatile private var hw: WebView? = null
    private val hwKill = Runnable { try { hw?.destroy() } catch (_: Throwable) {}; hw = null }

    /** جسر خفيف للصفحة المخفية: اللي يهم التجديد بس (setLink / refreshFail) */
    private class HeadlessBridge {
        @JavascriptInterface fun setLink(id: Long, url: String) { DownloadQueue.setLink(id, url) }
        @JavascriptInterface fun refreshFail(id: Long, msg: String) { DownloadQueue.refreshFail(id, msg) }
        @JavascriptInterface fun appVersion(): Int = BuildConfig.VERSION_CODE
        @JavascriptInterface fun dlActive(): Int = DownloadQueue.activeCount()
    }

    private fun serverUrl(): String {
        val b = BuildConfig.SERVER_URL
        if (b.startsWith("http") && !b.contains("CHANGE-ME")) return b
        return app?.getSharedPreferences("cfg", Context.MODE_PRIVATE)?.getString("url", "") ?: ""
    }

    private fun evalWait(w: WebView, code: String, ms: Long): String? {
        val latch = CountDownLatch(1)
        var out: String? = null
        mainH.post {
            try { w.evaluateJavascript(code) { out = it; latch.countDown() } } catch (_: Throwable) { latch.countDown() }
        }
        try { latch.await(ms, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        return out
    }

    private fun hasRefresh(w: WebView) = evalWait(w, "typeof window.dlRefresh", 3000) == "\"function\""

    /** صفحة مخفية بتفتح لينك السيرفر بنفس تسجيل الدخول والمفاتيح (localStorage) وتفضل 4 دقايق بس */
    private fun headless(): WebView? {
        val a = app ?: return null
        val url = serverUrl()
        if (!url.startsWith("http")) return null
        synchronized(hwLock) {
            mainH.removeCallbacks(hwKill)
            var w = hw
            if (w == null) {
                val latch = CountDownLatch(1)
                mainH.post {
                    try {
                        val nw = WebView(a)
                        nw.settings.apply {
                            javaScriptEnabled = true; domStorageEnabled = true
                            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        }
                        nw.addJavascriptInterface(HeadlessBridge(), "AndroidPlayer")
                        nw.webViewClient = object : WebViewClient() {
                            @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
                            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean {
                                hw = null
                                try { v.destroy() } catch (_: Throwable) {}
                                return true
                            }
                        }
                        nw.loadUrl(url)
                        hw = nw
                    } catch (_: Throwable) {}
                    latch.countDown()
                }
                try { latch.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                w = hw
            }
            if (w == null) return null
            val t0 = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - t0 < 45_000) {
                if (hasRefresh(w)) { mainH.postDelayed(hwKill, 240_000); return w }
                try { Thread.sleep(700) } catch (_: InterruptedException) {}
            }
            mainH.post(hwKill)
            return null
        }
    }

    private fun refreshPage(): WebView? {
        val m = MainActivity.inst
        if (m != null && !m.isDestroyed) {
            try { val w = m.web; if (hasRefresh(w)) return w } catch (_: Throwable) {}
        }
        return headless()
    }

    /** بيطلب من الصفحة (المفتوحة أو المخفية) تجدّد الرابط من الأصل وبيستنى الرد لحد 5 دقايق */
    fun requestRefresh(item: Item): String? {
        if (item.src.isEmpty()) return null
        item.newUrl = null; item.refreshErr = null
        val w = refreshPage() ?: return null
        val js = "window.dlRefresh&&window.dlRefresh(${item.id},${JSONObject.quote(item.src)})"
        mainH.post { try { w.evaluateJavascript(js, null) } catch (_: Throwable) {} }
        val t0 = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - t0 < 300_000) {
            if (item.cancel) return null
            item.newUrl?.let { return it }
            if (item.refreshErr != null) return null
            try { Thread.sleep(300) } catch (_: InterruptedException) {}
        }
        return null
    }

    fun remove(item: Item) {
        if (item.state != State.RUNNING) { dropPartial(item); items.remove(item) }
        save()
    }

    fun clearFinished() {
        val rm = items.filter {
            it.state == State.CANCELED || (it.state == State.FAILED && it.partUri == null && !(it.ytdl && it.tmpDir != null))
        }
        rm.forEach { dropPartial(it) }
        items.removeAll(rm.toSet())   // المكتمل بيفضل عشان تشغّله من التطبيق؛ امسحه بالسلة 🗑
        save()
    }

    /** بيشيل المكتمل من القايمة بس (الملفات نفسها بتفضل في الجهاز) */
    fun clearDone() {
        items.removeAll { it.state == State.DONE }
        save()
    }

    /** ترتيب الملف في الطابور (1 = اللي جاي بعد الحالي) */
    fun queuePos(item: Item): Int = items.filter { it.state == State.QUEUED }.indexOf(item) + 1

    fun batchItems(): List<Item> = items.filter { it.batch == batch }
}

class DownloadService : Service() {
    private val lock = Any()
    private var running = false
    private var lastStartId = 0
    private var lastNotify = 0L
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    companion object {
        private const val CH = "dl_progress"
        private const val CH_DONE = "dl_done"
        private const val NOTIF_ID = 4711

        // yt-dlp: المحرك بيتجهّز مرة واحدة بس (أول مرة بياخد كام ثانية)
        private val YT_LOCK = Any()
        @Volatile private var ytReady = false
        private val YT_DEST = Regex("""\[download\] Destination: (.+)""")
        private val YT_SIZE = Regex("""of\s+~?\s*([\d.]+)\s*([KMGT]?i?B)""", RegexOption.IGNORE_CASE)
        private val YT_SPD = Regex("""at\s+([\d.]+)\s*([KMGT]?i?B)/s""", RegexOption.IGNORE_CASE)
        private const val UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
    }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onDestroy() {
        try { if (wake?.isHeld == true) wake?.release() } catch (_: Throwable) {}
        try { if (wifi?.isHeld == true) wifi?.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    private fun nm() = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Suppress("DEPRECATION")
    override fun onCreate() {
        super.onCreate()
        // الشاشة مقفولة: من غير WakeLock المعالج بينام والتحميل بيقف، ومن غير WifiLock الواي فاي بيدخل توفير الطاقة
        try {
            wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "torflix:download")
                .apply { setReferenceCounted(false); acquire(10 * 60 * 60 * 1000L) }
        } catch (_: Throwable) {}
        try {
            wifi = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "torflix:download")
                .apply { setReferenceCounted(false); acquire() }
        } catch (_: Throwable) {}
        if (Build.VERSION.SDK_INT >= 26) {
            val mgr = nm()
            mgr.createNotificationChannel(NotificationChannel(CH, "تقدم التحميل", NotificationManager.IMPORTANCE_LOW))
            mgr.createNotificationChannel(NotificationChannel(CH_DONE, "اكتمال التحميل", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = buildNotif(null)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIF_ID, n)
        synchronized(lock) {
            lastStartId = startId
            if (!running) {
                running = true
                Thread { loop() }.start()
            }
        }
        return START_NOT_STICKY
    }

    /** ملف ورا ملف: لما واحد يخلص (أو يفشل) الشغل بيروح للي بعده لوحده */
    private fun loop() {
        while (true) {
            val next = synchronized(lock) {
                val x = DownloadQueue.items.firstOrNull { it.state == DownloadQueue.State.QUEUED }
                if (x == null) running = false
                x
            } ?: break
            download(next)
        }
        main.post {
            synchronized(lock) {
                if (!running) {
                    stopForeground(true)
                    stopSelf(lastStartId)
                }
            }
        }
    }

    // ---------- التحميل ----------
    private class Sink(val out: OutputStream, val uri: Uri?, val file: File?) {
        fun finish(ctx: Context): String {
            try { out.flush(); out.close() } catch (_: Throwable) {}
            if (uri != null) {
                if (Build.VERSION.SDK_INT >= 29) {
                    val v = ContentValues()
                    v.put(MediaStore.Downloads.IS_PENDING, 0)
                    ctx.contentResolver.update(uri, v, null, null)
                }
                return uri.toString()
            }
            return Uri.fromFile(file!!).toString()
        }
        fun abort(ctx: Context) {
            try { out.close() } catch (_: Throwable) {}
            if (uri != null) try { ctx.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            file?.delete()
        }
    }

    private fun safeName(n: String): String {
        var s = n.replace(Regex("[\\\\/:*?\"<>|]+"), "_").trim()
        if (s.isEmpty()) s = "video"
        if (!s.contains('.')) s += ".mp4"
        return s.take(150)
    }

    /** اسم الملف على الجهاز: لو الرقم اتعرف من الرابط بس، بنضيفه في الأول عشان الملفات تتفرق */
    private fun saveName(item: DownloadQueue.Item): String {
        val e = item.ep
        return if (e != null && dlEp(item.name) == null)
            String.format(java.util.Locale.US, "S%02dE%02d - ", e.first, e.second) + item.name else item.name
    }

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: if (ext == "mkv") "video/x-matroska" else "application/octet-stream"
    }

    private fun openSink(name: String): Sink {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mimeOf(name))
                put(MediaStore.Downloads.IS_PENDING, 1)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TorFlix")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                ?: throw IOException("مقدرتش أنشئ الملف في التخزين")
            val os = contentResolver.openOutputStream(uri) ?: throw IOException("مقدرتش أفتح الملف للكتابة")
            return Sink(BufferedOutputStream(os, 256 * 1024), uri, null)
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        dir.mkdirs()
        var f = File(dir, name)
        var i = 1
        while (f.exists()) {
            f = File(dir, name.substringBeforeLast('.') + " ($i)." + name.substringAfterLast('.', "mp4"))
            i++
        }
        return Sink(BufferedOutputStream(FileOutputStream(f), 256 * 1024), null, f)
    }

    private class RSink(val ch: FileChannel, val pfd: ParcelFileDescriptor?, val raf: RandomAccessFile?, val uri: Uri?, val file: File?) {
        fun close() = closeAll()
        fun uriString(): String = uri?.toString() ?: Uri.fromFile(file!!).toString()
        private fun closeAll() {
            try { ch.close() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            try { raf?.close() } catch (_: Throwable) {}
        }
        fun finish(ctx: Context): String {
            try { ch.force(false) } catch (_: Throwable) {}
            closeAll()
            if (uri != null) {
                if (Build.VERSION.SDK_INT >= 29) {
                    val v = ContentValues()
                    v.put(MediaStore.Downloads.IS_PENDING, 0)
                    ctx.contentResolver.update(uri, v, null, null)
                }
                return uri.toString()
            }
            return Uri.fromFile(file!!).toString()
        }
        fun abort(ctx: Context) {
            closeAll()
            if (uri != null) try { ctx.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
            file?.delete()
        }
    }

    /** ملف بكتابة عشوائية (عشان كل اتصال يكتب الجزء بتاعه في مكانه) */
    private fun openRSink(name: String, total: Long): RSink {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mimeOf(name))
                put(MediaStore.Downloads.IS_PENDING, 1)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TorFlix")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                ?: throw IOException("مقدرتش أنشئ الملف في التخزين")
            val pfd = contentResolver.openFileDescriptor(uri, "rw") ?: throw IOException("مقدرتش أفتح الملف للكتابة")
            try { android.system.Os.ftruncate(pfd.fileDescriptor, total) } catch (_: Throwable) {}
            return RSink(FileOutputStream(pfd.fileDescriptor).channel, pfd, null, uri, null)
        }
        val dir = getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: filesDir
        dir.mkdirs()
        var f = File(dir, name)
        var i = 1
        while (f.exists()) {
            f = File(dir, name.substringBeforeLast('.') + " ($i)." + name.substringAfterLast('.', "mp4"))
            i++
        }
        val raf = RandomAccessFile(f, "rw")
        raf.setLength(total)
        return RSink(raf.channel, null, raf, null, f)
    }

    /** بيفتح الملف الناقص اللي اتحفظ قبل كده عشان نكمّل عليه */
    private fun openExisting(u: String): RSink {
        if (u.startsWith("file:")) {
            val f = File(Uri.parse(u).path ?: throw IOException("الملف الناقص ضاع"))
            if (!f.exists()) throw IOException("الملف الناقص اتمسح — ابدأ من جديد")
            val raf = RandomAccessFile(f, "rw")
            return RSink(raf.channel, null, raf, null, f)
        }
        val uri = Uri.parse(u)
        val pfd = try { contentResolver.openFileDescriptor(uri, "rw") } catch (_: Throwable) { null }
            ?: throw IOException("الملف الناقص اتمسح — ابدأ من جديد")
        return RSink(FileOutputStream(pfd.fileDescriptor).channel, pfd, null, uri, null)
    }

    /** بيجرّب الرابط: لو بيدعم الاستكمال بيرجّع (الرابط النهائي، حجم الملف) */
    private fun probeUrl(u: String): Pair<String, Long>? {
        return try {
            val (c, f) = open(u, "bytes=0-0")
            try {
                if (c.responseCode != 206) null
                else {
                    val t = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                    if (t == null || t <= 0) null else Pair(f, t)
                }
            } finally { try { c.disconnect() } catch (_: Throwable) {} }
        } catch (_: Exception) { null }
    }

    /** بيفتح الاتصال ويمشي ورا التحويلات؛ بيرجّع (الاتصال، الرابط النهائي) */
    private fun open(start: String, range: String? = null): Pair<HttpURLConnection, String> {
        var u = start
        for (i in 0..6) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.connectTimeout = 20000
            c.readTimeout = 30000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", UA)
            c.setRequestProperty("Accept", "*/*")
            if (range != null) c.setRequestProperty("Range", range)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc == null) throw IOException("تحويل غير صالح")
                u = URL(URL(u), loc).toString()
                continue
            }
            if (code !in 200..299) { c.disconnect(); throw IOException("HTTP $code") }
            return Pair(c, u)
        }
        throw IOException("تحويلات كتير")
    }

    private fun download(item: DownloadQueue.Item) {
        if (item.ytdl) { downloadYtdl(item); return }
        item.state = DownloadQueue.State.RUNNING
        val resume = DownloadQueue.canResume(item)
        if (resume) item.done = item.gots!!.sum()
        else { item.done = 0; item.total = 0; item.segs = IntArray(0); item.partUri = null; item.gots = null; item.chunk = 0 }
        item.speed = 0; item.error = ""; item.note = ""
        item.paused = false; item.conns = 0
        notifyProgress(item, true)
        var conn: HttpURLConnection? = null
        var sink: Sink? = null
        var rs: RSink? = null
        try {
            val want = DownloadQueue.conns.coerceIn(1, 16)
            if (resume) {
                val r = openExisting(item.partUri!!)
                rs = r
                var p = probeUrl(item.url)
                if (p == null) {
                    // الرابط انتهى: نجدّده من الـdebrid ونكمّل من نفس المكان
                    item.note = "🔄 بجدد الرابط..."
                    val nu = DownloadQueue.requestRefresh(item)
                        ?: throw IOException(if (item.src.isEmpty()) "الرابط انتهى ومينفعش يتجدّد — ابدأ من جديد" else "ماقدرتش أجدّد الرابط — افتح التطبيق وجرّب تاني")
                    item.url = nu
                    p = probeUrl(nu) ?: throw IOException("الرابط الجديد مش بيدعم الاستكمال")
                    item.note = ""
                }
                if (p.second != item.total) throw IOException("الملف اتغيّر (حجم مختلف) — ابدأ من جديد")
                downloadSegmented(item, p.first, item.total, r, want, item.chunk, item.gots)
                item.uri = r.finish(this)
                item.partUri = null; item.gots = null
            } else {
                val rng0 = if (want > 1) "bytes=0-0" else null
                val first = try { open(item.url, rng0) } catch (e: IOException) {
                    // الرابط القديم مات (بعد ساعات/يوم): نجيب رابط جديد من الأصل ونبدأ بيه تلقائي
                    if (item.src.isNotEmpty() && Regex("HTTP (401|403|404|410)").containsMatchIn(e.message ?: "")) {
                        item.note = "🔄 بجدد الرابط..."
                        val nu = DownloadQueue.requestRefresh(item)
                            ?: throw IOException("ماقدرتش أجدّد الرابط — جرّب تاني")
                        item.url = nu; item.note = ""
                        open(nu, rng0)
                    } else throw e
                }
                val (c0, fin) = first
                conn = c0
                item.fname = dlFileNameOf(c0, fin)
                if (item.ep == null && dlEp(item.name) == null) item.ep = dlEp(item.fname)
                var segTotal = -1L
                if (want > 1 && c0.responseCode == 206) {
                    segTotal = c0.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
                    c0.disconnect()
                    conn = null
                    if (segTotal < 2L * 1024 * 1024) {
                        conn = open(fin).first
                        segTotal = -1L
                    }
                }
                if (segTotal > 0) {
                    item.total = segTotal
                    val r = openRSink(safeName(saveName(item)), segTotal)
                    rs = r
                    item.partUri = r.uriString()
                    downloadSegmented(item, fin, segTotal, r, want, 0L, null)
                    item.uri = r.finish(this)
                    item.partUri = null; item.gots = null
                } else {
                    val cc = conn!!
                    item.total = cc.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    val sk = openSink(safeName(saveName(item)))
                    sink = sk
                    cc.inputStream.use { input ->
                        val buf = ByteArray(64 * 1024)
                        var lastT = SystemClock.elapsedRealtime()
                        var lastB = 0L
                        while (true) {
                            if (item.cancel) throw IOException("canceled")
                            val r = input.read(buf)
                            if (r < 0) break
                            sk.out.write(buf, 0, r)
                            item.done += r
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastT >= 700) {
                                item.speed = (item.done - lastB) * 1000 / (now - lastT)
                                lastT = now
                                lastB = item.done
                                notifyProgress(item, false)
                            }
                        }
                    }
                    if (item.total > 0 && item.done < item.total) throw IOException("الملف وصل ناقص")
                    item.uri = sk.finish(this)
                }
            }
            item.speed = 0
            item.conns = 0
            item.note = ""
            item.fin = System.currentTimeMillis()
            item.state = DownloadQueue.State.DONE
            notifyDone(item)
        } catch (e: Exception) {
            sink?.abort(this)
            item.speed = 0
            item.conns = 0
            item.note = ""
            if (item.cancel) {
                rs?.abort(this)
                DownloadQueue.dropPartial(item)
                item.state = DownloadQueue.State.CANCELED
            } else {
                // لو في تقدّم بنسيب الملف الناقص عشان تكمّل منه بعدين
                if (rs != null) {
                    if (item.done > 0 && DownloadQueue.canResume(item)) rs.close()
                    else { rs.abort(this); DownloadQueue.dropPartial(item) }
                }
                item.state = DownloadQueue.State.FAILED
                val m = (e.message ?: "فشل التحميل").take(80)
                item.error = if (DownloadQueue.canResume(item)) "$m — دوس ▶ تكمّل من نفس المكان" else m
            }
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
            DownloadQueue.account(item, true)
            DownloadQueue.save()
        }
    }

    // ---------- تحميل بمحرك yt-dlp (+1000 موقع) ----------
    private fun ensureYt(): Boolean = synchronized(YT_LOCK) {
        if (ytReady) return@synchronized true
        try {
            YoutubeDL.getInstance().init(applicationContext)
            try { FFmpeg.getInstance().init(applicationContext) } catch (_: Throwable) {}
            ytReady = true
            true
        } catch (_: Throwable) { false }
    }

    private fun ytBytes(n: String, u: String): Long {
        val v = n.toDoubleOrNull() ?: return 0L
        val m = when (u.uppercase()) {
            "KIB", "KB" -> 1024.0
            "MIB", "MB" -> 1048576.0
            "GIB", "GB" -> 1073741824.0
            "TIB", "TB" -> 1099511627776.0
            else -> 1.0
        }
        return (v * m).toLong()
    }

    /** رسالة الخطأ من yt-dlp بشكل مختصر ومفهوم */
    private fun ytErr(e: Throwable): String {
        val all = (e.message ?: "").trim()
        val line = all.lines().lastOrNull { it.contains("ERROR:") }
            ?: all.lines().firstOrNull { it.isNotBlank() } ?: "فشل التحميل"
        val s = line.substringAfter("ERROR:").trim()
        return when {
            s.contains("Unsupported URL", true) -> "الرابط ده مش مدعوم"
            s.contains("Sign in", true) || s.contains("not a bot", true) || s.contains("login", true) ->
                "الموقع طالب تسجيل دخول (محتاج Cookies)"
            s.contains("Unable to resolve", true) || s.contains("unreachable", true) || s.contains("timed out", true) ->
                "مشكلة في النت"
            else -> s.ifEmpty { "فشل التحميل" }.take(80)
        }
    }

    /** الملف النهائي في المجلد المؤقت (أكبر ملف مش ناقص) */
    private fun pickOutput(dir: File): File? = dir.listFiles()
        ?.filter {
            it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") &&
                !it.name.endsWith(".temp") && !it.name.contains(".part-")
        }
        ?.maxByOrNull { it.length() }

    /** بيقرا سطر من مخرجات yt-dlp: الاسم، الحجم، السرعة، والنسبة */
    private fun onYtLine(item: DownloadQueue.Item, p: Float, line: String) {
        if (item.autoName) {
            YT_DEST.find(line)?.let { m ->
                var n = File(m.groupValues[1].trim()).name.substringBeforeLast('.')
                n = n.replace(Regex("\\.f[\\w-]+$"), "")
                if (n.isNotBlank()) item.name = n
            }
        }
        if (line.contains("[Merger]") || line.contains("[VideoRemuxer]")) item.note = "🔧 بدمج الصوت والصورة..."
        else if (line.contains("[ExtractAudio]")) item.note = "🎵 بحوّل الصوت..."
        if (line.startsWith("[download]") && line.contains("%")) {
            YT_SIZE.find(line)?.let { m ->
                val s = ytBytes(m.groupValues[1], m.groupValues[2])
                if (s > 0) item.total = s
            }
            YT_SPD.find(line)?.let { m -> item.speed = ytBytes(m.groupValues[1], m.groupValues[2]) }
            if (p >= 0f && item.total > 0) item.done = (item.total * (p / 100.0)).toLong()
        }
        notifyProgress(item, false)
    }

    private fun downloadYtdl(item: DownloadQueue.Item) {
        item.state = DownloadQueue.State.RUNNING
        item.done = 0; item.total = 0; item.segs = IntArray(0)
        item.speed = 0; item.error = ""; item.note = ""
        item.paused = false; item.conns = 0
        notifyProgress(item, true)
        val dir = File(getExternalFilesDir("ytdl") ?: File(filesDir, "ytdl"), item.id.toString())
        item.tmpDir = dir.absolutePath
        var sink: Sink? = null
        try {
            dir.mkdirs()
            item.note = "🔧 بجهّز المحرك..."
            if (!ensureYt()) throw IOException("مقدرتش أجهّز محرك التحميل")
            item.note = ""
            if (item.cancel) throw IOException("canceled")

            val rq = YoutubeDLRequest(item.url)
            rq.addOption("--no-playlist")
            rq.addOption("--newline")
            rq.addOption("--no-mtime")
            rq.addOption("--retries", "10")
            rq.addOption("--fragment-retries", "10")
            rq.addOption("-N", DownloadQueue.conns.coerceIn(1, 16).toString())
            rq.addOption("-o", dir.absolutePath + "/%(title).150B.%(ext)s")
            if (item.audio.isNotEmpty()) {
                rq.addOption("-x")
                rq.addOption("--audio-format", item.audio)
                rq.addOption("--audio-quality", "0")
                rq.addOption("-f", item.fmt.ifEmpty { "ba/b" })
            } else {
                rq.addOption("-f", item.fmt.ifEmpty { "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b" })
                rq.addOption("--merge-output-format", "mp4")
            }

            YoutubeDL.getInstance().execute(rq, ytPid(item)) { p: Float, _: Long, line: String ->
                onYtLine(item, p, line)
            }

            if (item.cancel) throw IOException("canceled")
            val out = pickOutput(dir) ?: throw IOException("التحميل خلص من غير ملف")
            // نقل الملف من المجلد المؤقت لمجلد التحميلات (Download/TorFlix)
            item.note = "📁 بنقل الملف للتحميلات..."
            item.speed = 0
            item.total = out.length(); item.done = out.length()
            notifyProgress(item, true)
            val sk = openSink(safeName(out.name))
            sink = sk
            FileInputStream(out).use { ins ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    if (item.cancel) throw IOException("canceled")
                    val r = ins.read(buf)
                    if (r < 0) break
                    sk.out.write(buf, 0, r)
                }
            }
            item.uri = sk.finish(this)
            item.fname = out.name
            if (item.autoName) { item.name = out.nameWithoutExtension; item.autoName = false }
            try { dir.deleteRecursively() } catch (_: Throwable) {}
            item.tmpDir = null
            item.speed = 0; item.conns = 0; item.note = ""; item.paused = false
            item.fin = System.currentTimeMillis()
            item.state = DownloadQueue.State.DONE
            notifyDone(item)
        } catch (e: Exception) {
            sink?.abort(this)
            item.speed = 0; item.conns = 0; item.note = ""
            if (item.cancel) {
                try { dir.deleteRecursively() } catch (_: Throwable) {}
                item.tmpDir = null
                item.state = DownloadQueue.State.CANCELED
            } else if (item.paused) {
                item.paused = false
                item.state = DownloadQueue.State.FAILED
                item.error = "متوقف — دوس ▶ تكمّل من نفس المكان"
            } else {
                item.state = DownloadQueue.State.FAILED
                item.error = ytErr(e) + " — دوس ▶ تحاول تاني"
            }
        } finally {
            DownloadQueue.account(item, true)
            DownloadQueue.save()
        }
    }

    /** تحميل متعدد الاتصالات زي IDM + استكمال: التقدّم بيتحفظ، والرابط بيتجدّد لو انتهى */
    private fun downloadSegmented(item: DownloadQueue.Item, url0: String, total: Long, sk: RSink, want: Int, chunkIn: Long, initGot: LongArray?) {
        val chunk = if (chunkIn > 0) chunkIn else maxOf(1L shl 20, (total + 63) / 64)
        val n = ((total + chunk - 1) / chunk).toInt()
        val got = AtomicLongArray(n)
        val doneBytes = AtomicLong(0)
        if (initGot != null && initGot.size == n) {
            for (k in 0 until n) { got.set(k, initGot[k]); doneBytes.addAndGet(initGot[k]) }
        }
        item.chunk = chunk
        val next = AtomicInteger(0)
        val active = AtomicInteger(0)
        val fail = AtomicReference<String?>(null)
        val curUrl = AtomicReference(url0)
        val refreshLock = Any()
        val refreshN = AtomicInteger(0)
        fun lenOf(i: Int) = minOf(total, (i + 1) * chunk) - i * chunk
        fun snapshot() { item.gots = LongArray(n) { got.get(it) } }
        snapshot()

        fun refresh(bad: String): Boolean = synchronized(refreshLock) {
            if (curUrl.get() != bad) return@synchronized true
            if (refreshN.incrementAndGet() > 6) return@synchronized false   // الرابط الجديد بيموت تاني وتاني: نوقف
            item.note = "🔄 بجدد الرابط..."
            val nu = DownloadQueue.requestRefresh(item) ?: return@synchronized false
            val pr = probeUrl(nu)
            if (pr == null || pr.second != total) return@synchronized false
            curUrl.set(pr.first)
            item.url = nu
            item.note = ""
            true
        }

        val worker = Runnable {
            val buf = ByteArray(64 * 1024)
            while (true) {
                if (item.cancel || fail.get() != null) return@Runnable
                val i = next.getAndIncrement()
                if (i >= n) return@Runnable
                val s = i * chunk
                val e = s + lenOf(i) - 1
                var tries = 0
                while (got.get(i) < lenOf(i)) {
                    if (item.cancel || fail.get() != null) return@Runnable
                    if (item.paused) { try { Thread.sleep(200) } catch (_: InterruptedException) {}; continue }
                    val before = got.get(i)
                    val used = curUrl.get()
                    var c: HttpURLConnection? = null
                    var counted = false
                    try {
                        active.incrementAndGet(); counted = true
                        c = open(used, "bytes=${s + before}-$e").first
                        if (c.responseCode != 206) throw IOException("السيرفر مش بيدعم التقسيم")
                        c.inputStream.use { inp ->
                            while (true) {
                                if (item.cancel || item.paused || fail.get() != null) break
                                val left = lenOf(i) - got.get(i)
                                if (left <= 0) break
                                val r = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                if (r < 0) break
                                val bb = ByteBuffer.wrap(buf, 0, r)
                                var pos = s + got.get(i)
                                while (bb.hasRemaining()) pos += sk.ch.write(bb, pos)
                                got.addAndGet(i, r.toLong())
                                doneBytes.addAndGet(r.toLong())
                            }
                        }
                        if (got.get(i) > before) tries = 0
                        else if (!item.paused && !item.cancel && ++tries > 6) { fail.compareAndSet(null, "السيرفر وقّف الإرسال"); return@Runnable }
                    } catch (ex: Exception) {
                        if (item.cancel) return@Runnable
                        val msg = ex.message ?: ""
                        if (Regex("HTTP (401|403|404|410)").containsMatchIn(msg) || msg.contains("مش بيدعم التقسيم")) {
                            // الرابط انتهى: نجدّده من الـdebrid ونكمّل
                            if (!refresh(used)) { fail.compareAndSet(null, if (item.src.isEmpty()) "الرابط انتهى ومينفعش يتجدّد" else "ماقدرتش أجدّد الرابط"); return@Runnable }
                            continue
                        }
                        if (got.get(i) > before) tries = 0
                        if (++tries > 6) { fail.compareAndSet(null, msg.ifEmpty { "فشل الاتصال" }.take(80)); return@Runnable }
                        try { Thread.sleep(1000L * tries) } catch (_: InterruptedException) {}
                    } finally {
                        if (counted) active.decrementAndGet()
                        try { c?.disconnect() } catch (_: Throwable) {}
                    }
                }
            }
        }

        val workers = (0 until minOf(want, n)).map { Thread(worker).also { t -> t.start() } }
        var lastT = SystemClock.elapsedRealtime()
        var lastB = doneBytes.get()
        var lastSave = lastT
        while (workers.any { it.isAlive }) {
            try { Thread.sleep(300) } catch (_: InterruptedException) {}
            val now = SystemClock.elapsedRealtime()
            val d = doneBytes.get()
            item.done = d
            if (now - lastT >= 700) {
                item.speed = if (item.paused) 0 else (d - lastB) * 1000 / (now - lastT)
                lastT = now; lastB = d
            }
            item.conns = active.get()
            item.segs = IntArray(n) { (got.get(it) * 100 / lenOf(it)).toInt() }
            if (now - lastSave >= 4000) { snapshot(); DownloadQueue.save(); lastSave = now }
            notifyProgress(item, false)
        }
        item.done = doneBytes.get()
        item.segs = IntArray(n) { (got.get(it) * 100 / lenOf(it)).toInt() }
        snapshot()
        fail.get()?.let { throw IOException(it) }
        if (item.cancel) throw IOException("canceled")
        if (doneBytes.get() < total) throw IOException("الملف وصل ناقص")
    }

    // ---------- الإشعارات ----------
    private fun openIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, DownloadsActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotif(item: DownloadQueue.Item?): Notification {
        val b = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent())
        if (item == null) {
            b.setContentTitle("جاري التحضير للتحميل...").setProgress(0, 0, true)
        } else {
            val batch = DownloadQueue.batchItems()
            val n = batch.size
            val fin = batch.count {
                it.state == DownloadQueue.State.DONE || it.state == DownloadQueue.State.FAILED || it.state == DownloadQueue.State.CANCELED
            }
            val pct = if (item.total > 0) (item.done * 100 / item.total).toInt() else 0
            b.setContentTitle(if (n > 1) "تحميل ملف ${minOf(fin + 1, n)} من $n" else "جاري التحميل")
                .setContentText(dlShortI(item) + (if (item.total > 0) " · $pct%" else "") +
                    (if (item.paused) " · ⏸ متوقف" else if (item.speed > 0) " · ${dlSize(item.speed)}/s" else ""))
                .setProgress(100, pct, item.total <= 0)
        }
        return b.build()
    }

    private fun notifyProgress(item: DownloadQueue.Item, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotify < 800) return
        lastNotify = now
        DownloadQueue.account(item)
        try { nm().notify(NOTIF_ID, buildNotif(item)) } catch (_: Throwable) {}
    }

    private fun notifyDone(item: DownloadQueue.Item) {
        try {
            val n = NotificationCompat.Builder(this, CH_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("اكتمل التحميل ✓")
                .setContentText(dlShortI(item))
                .setAutoCancel(true)
                .setContentIntent(openIntent())
                .build()
            nm().notify(2000 + (item.id % 1000).toInt(), n)
        } catch (_: Throwable) {}
    }
}
