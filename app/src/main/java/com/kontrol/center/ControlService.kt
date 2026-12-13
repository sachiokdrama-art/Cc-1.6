package com.kontrol.center

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.animation.ObjectAnimator
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.ResultReceiver
import android.view.animation.LinearInterpolator
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.StatusBarNotification
import android.telephony.TelephonyManager
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.app.ActivityManager
import android.media.AudioAttributes
import android.media.SoundPool
import android.view.animation.DecelerateInterpolator
import android.view.VelocityTracker
import android.animation.ValueAnimator
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class ControlService : AccessibilityService(), SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val triggers = mutableListOf<View>()
    private val refreshers = mutableListOf<() -> Unit>()
    private var panel: PanelRoot? = null
    private var bgCache: Bitmap? = null
    private var bgKey = ""
    private var torchOn = false
    private var mc: MediaController? = null
    private var mediaTick: Runnable? = null
    private var warnedWrite = false

    private val TXT = Color.rgb(28, 27, 31)
    private val TXT2 = Color.rgb(73, 69, 79)
    private val ACC get() = Prefs.accent(this)
    private val icons = HashMap<String, Drawable.ConstantState>()
    private var torchId: String? = null
    private val spinViews = HashMap<String, View>()
    private var soundPool: SoundPool? = null
    private var clickId = 0

    private val SPIN_DELAY = 170L

    /** Bunyi klik + putaran ikon. dir = 1 putar kanan, -1 putar kiri. */
    private fun click(spin: View?, dir: Float = 1f) {
        if (Prefs.click(this)) soundPool?.play(clickId, 0.7f, 0.7f, 1, 0, 1f)
        val v = spin ?: return
        v.animate().cancel()
        v.rotation = 0f
        v.animate().rotation(360f * dir).setDuration(380)
            .setInterpolator(DecelerateInterpolator()).withLayer().start()
    }

    private fun feedback(id: String) = click(spinViews[id], if (isOn(id)) -1f else 1f)

    /** Satu tombol: klik + animasi putar. late = tunda aksi sebentar supaya putarannya kelihatan sebelum panel menutup. */
    private fun tapable(v: View, icon: View?, late: Boolean = false, action: () -> Unit) {
        v.setOnClickListener {
            click(icon)
            if (late) handler.postDelayed({ action() }, SPIN_DELAY) else action()
        }
    }

    private val refreshRun = Runnable { if (panel != null) refreshers.forEach { it() } }

    private fun refreshLater() {
        handler.removeCallbacks(refreshRun)
        for (ms in longArrayOf(200, 1000, 2500)) handler.postDelayed(refreshRun, ms)
    }

    // ---------- Pantau perubahan status selama panel terbuka ----------
    private var watching = false
    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { handler.post(refreshRun) }
    }
    private val dataObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) { handler.post(refreshRun) }
    }

    private fun watch(on: Boolean) {
        if (on == watching) return
        watching = on
        if (on) {
            val f = IntentFilter().apply {
                addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                addAction("android.net.wifi.WIFI_AP_STATE_CHANGED")
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
                addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            }
            runCatching { registerReceiver(stateReceiver, f) }
            runCatching {
                contentResolver.registerContentObserver(Settings.Global.getUriFor("mobile_data"), false, dataObserver)
            }
        } else {
            runCatching { unregisterReceiver(stateReceiver) }
            runCatching { contentResolver.unregisterContentObserver(dataObserver) }
        }
    }

    // ---------- Penutup layar selama otomatisasi (supaya Pengaturan tidak kelihatan berkedip) ----------
    private var busy: View? = null
    private var busyAnim: ObjectAnimator? = null
    private val busyGuard = Runnable { hideBusy() }

    private fun showBusy() {
        handler.removeCallbacks(busyGuard)
        handler.postDelayed(busyGuard, 6000)
        if (busy != null) return
        val spinner = ImageView(this).apply { setImageResource(R.drawable.ic_rotate); setColorFilter(Color.WHITE) }
        val v = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(242, 12, 12, 16))
            isClickable = true
            addView(spinner, FrameLayout.LayoutParams(d(40), d(40), Gravity.CENTER))
        }
        val lp = WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        if (runCatching { wm.addView(v, lp) }.isSuccess) {
            busy = v
            busyAnim = ObjectAnimator.ofFloat(spinner, View.ROTATION, 0f, 360f).apply {
                duration = 700; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator(); start()
            }
        }
    }

    private fun hideBusy(instant: Boolean = false) {
        handler.removeCallbacks(busyGuard)
        val v = busy ?: return
        busy = null
        val a = busyAnim
        busyAnim = null
        if (instant) {
            a?.cancel(); runCatching { wm.removeView(v) }
            return
        }
        v.animate().alpha(0f).setDuration(120).withEndAction {
            a?.cancel(); runCatching { wm.removeView(v) }
        }.start()
    }

    private var tapJob = 0

    /**
     * Tanpa root/ADB: buka halaman pengaturan di belakang penutup layar, tekan saklarnya lewat
     * aksesibilitas, lalu langsung kembali. Polling rapat (70 ms) supaya secepat mungkin.
     */
    private fun tapSetting(intent: Intent, words: List<String>) {
        hidePanel()
        val job = ++tapJob
        showBusy()
        val started = runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        if (!started) { hideBusy(true); open("android.settings.WIRELESS_SETTINGS"); return }
        val t0 = SystemClock.uptimeMillis()

        fun verify(sw0: Boolean, n: Int) {
            if (job != tapJob) return
            val now = findSwitch(words)
            if (now != null && now.isChecked != sw0) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                handler.postDelayed({ if (job == tapJob) hideBusy() }, 260)
            } else if (n < 16) {
                handler.postDelayed({ verify(sw0, n + 1) }, 80)
            } else {
                // Mungkin muncul dialog konfirmasi: serahkan ke pengguna.
                hideBusy()
            }
        }

        fun poll() {
            if (job != tapJob) return
            val sw = findSwitch(words)
            if (sw == null) {
                if (SystemClock.uptimeMillis() - t0 < 3500) handler.postDelayed({ poll() }, 70)
                else {
                    hideBusy()
                    Toast.makeText(this, "Saklar tidak ketemu, tekan manual", Toast.LENGTH_LONG).show()
                }
                return
            }
            val before = sw.isChecked
            var target: AccessibilityNodeInfo? = sw
            while (target != null && !target.isClickable) target = target.parent
            target?.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ verify(before, 0) }, 80)
        }
        handler.postDelayed({ poll() }, 100)
    }

    private fun checkables(n: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (n.isCheckable) out.add(n)
        for (i in 0 until n.childCount) n.getChild(i)?.let { checkables(it, out) }
    }

    private fun texts(n: AccessibilityNodeInfo, sb: StringBuilder = StringBuilder()): StringBuilder {
        sb.append(n.text ?: "").append(' ').append(n.contentDescription ?: "").append(' ')
        for (i in 0 until n.childCount) n.getChild(i)?.let { texts(it, sb) }
        return sb
    }

    /** Hanya saklar yang barisnya memuat kata kunci, supaya tidak salah tekan. */
    private fun findSwitch(words: List<String>): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString().orEmpty()
        if (listOf("settings", "phone", "oppo", "coloros", "simsettings").none { it in pkg }) return null
        val all = mutableListOf<AccessibilityNodeInfo>()
        checkables(root, all)
        for (sw in all) {
            var n: AccessibilityNodeInfo = sw
            for (level in 0 until 4) {
                val t = texts(n).toString().lowercase()
                if ("roaming" !in t && words.any { it in t }) return sw
                val p = n.parent ?: break
                val inside = mutableListOf<AccessibilityNodeInfo>()
                checkables(p, inside)
                if (inside.size != 1) break
                n = p
            }
        }
        return null
    }

    // Data seluler: Android 8 tidak mengizinkan app biasa mengubahnya langsung (butuh izin sistem),
    // jadi jalurnya otomatisasi cepat di atas.
    private fun toggleData() = tapSetting(
        Intent(Settings.ACTION_DATA_ROAMING_SETTINGS), listOf("data seluler", "mobile data", "data mobile", "cellular data")
    )

    // ---------- Hotspot langsung (tanpa masuk pengaturan) ----------
    private fun hotspotOn(): Boolean = runCatching {
        val w = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        w.javaClass.getMethod("isWifiApEnabled").invoke(w) as Boolean
    }.getOrDefault(false)

    /** Android 8.0: ConnectivityManager.startTethering/stopTethering cukup dengan izin "Ubah pengaturan sistem". */
    private fun tether(start: Boolean): Boolean = runCatching {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        if (start) {
            val f = ConnectivityManager::class.java.getDeclaredField("mService").apply { isAccessible = true }
            val svc = f.get(cm)!!
            val m = svc.javaClass.methods.first { it.name == "startTethering" }
            val args = m.parameterTypes.map { t ->
                when (t) {
                    Int::class.javaPrimitiveType -> 0
                    Boolean::class.javaPrimitiveType -> false
                    ResultReceiver::class.java -> object : ResultReceiver(handler) {}
                    String::class.java -> packageName
                    else -> null
                }
            }.toTypedArray()
            m.invoke(svc, *args)
        } else {
            val m = ConnectivityManager::class.java.getDeclaredMethod("stopTethering", Int::class.javaPrimitiveType)
            m.isAccessible = true
            m.invoke(cm, 0)
        }
        true
    }.getOrDefault(false)

    private fun toggleHotspot() {
        if (!Settings.System.canWrite(this)) {
            hidePanel()
            Toast.makeText(this, "Aktifkan izin \"Ubah pengaturan sistem\" untuk Control Center, lalu coba lagi", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return
        }
        val was = hotspotOn()
        if (!tether(!was)) { openHotspot(); return }
        handler.postDelayed({
            if (hotspotOn() == was)
                Toast.makeText(this, "Hotspot belum berubah, cek pengaturan hotspot", Toast.LENGTH_LONG).show()
        }, 3500)
    }

    /** Cadangan kalau cara langsung ditolak sistem. */
    private fun openHotspot() = tapSetting(
        Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"), listOf("hotspot")
    )

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(id: String, enabled: Boolean) {
            if (id == torchId) { torchOn = enabled; if (panel != null) refreshers.forEach { it() } }
        }
    }

    private fun appIcon(pkg: String): Drawable? {
        icons[pkg]?.let { return it.newDrawable(resources) }
        val icon = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
        icon?.constantState?.let { icons[pkg] = it }
        return icon
    }

    /** Skala mengikuti sisi terpendek layar (dp sudah mengikuti DPI HP). */
    private val scale: Float
        get() = resources.displayMetrics.let { (minOf(it.widthPixels, it.heightPixels) / it.density / 392f).coerceIn(0.82f, 1.15f) }
    private val landscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private fun d(n: Int) = (n * resources.displayMetrics.density * scale).toInt()

    override fun onServiceConnected() {
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        Prefs.sp(this).registerOnSharedPreferenceChangeListener(this)
        buildTriggers()
        runCatching {
            val cm = getSystemService(CAMERA_SERVICE) as CameraManager
            torchId = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            cm.registerTorchCallback(torchCallback, handler)
        }
        soundPool = SoundPool.Builder().setMaxStreams(2).setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()
        ).build()
        loadClick()
        Thread { runCatching { cachedBg() } }.start()
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onSharedPreferenceChanged(s: SharedPreferences?, k: String?) {
        if (k == "klikv") loadClick()
        if (k == "w" || k == "h" || k == "p") buildTriggers()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (panel == null) icons.clear()
    }

    private fun loadClick() {
        val pool = soundPool ?: return
        if (clickId != 0) pool.unload(clickId)
        val custom = File(filesDir, "klik_custom")
        clickId = if (custom.exists()) pool.load(custom.path, 1) else pool.load(this, R.raw.klik, 1)
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        panel?.let { runCatching { wm.removeView(it) }; panel = null }
        stopMedia()
        watch(false)
        buildTriggers()
    }

    override fun onDestroy() {
        soundPool?.release()
        runCatching { (getSystemService(CAMERA_SERVICE) as CameraManager).unregisterTorchCallback(torchCallback) }
        Prefs.sp(this).unregisterOnSharedPreferenceChangeListener(this)
        stopMedia()
        watch(false)
        hideBusy(true)
        triggers.forEach { runCatching { wm.removeView(it) } }
        panel?.let { runCatching { wm.removeView(it) } }
        super.onDestroy()
    }
    // ---------- Area pemicu ----------
    private fun buildTriggers() {
        triggers.forEach { runCatching { wm.removeView(it) } }
        triggers.clear()
        val w = resources.displayMetrics.widthPixels * Prefs.width(this) / 100
        val h = d(Prefs.height(this))
        for (left in listOf(true, false)) {
            val v = View(this)
            v.setBackgroundColor(if (Prefs.preview(this)) 0x66000000 else Color.TRANSPARENT)
            var y0 = 0f
            var opening: PanelRoot? = null
            var tracker: VelocityTracker? = null
            v.setOnTouchListener { _, e ->
                val raw = MotionEvent.obtain(e)
                raw.setLocation(e.rawX, e.rawY)
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        y0 = e.rawY; opening = null
                        tracker?.recycle()
                        tracker = VelocityTracker.obtain()
                        tracker?.addMovement(raw)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        tracker?.addMovement(raw)
                        if (opening == null && e.rawY - y0 > d(4)) opening = showPanel(left)
                        opening?.follow(e.rawY)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        tracker?.addMovement(raw)
                        tracker?.computeCurrentVelocity(1000)
                        opening?.release(e.rawY, tracker?.yVelocity ?: 0f, e.actionMasked == MotionEvent.ACTION_CANCEL)
                        opening = null
                    }
                }
                raw.recycle()
                true
            }
            val lp = WindowManager.LayoutParams(
                w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.TOP or (if (left) Gravity.START else Gravity.END)
            runCatching { wm.addView(v, lp); triggers.add(v) }
        }
    }

    // ---------- Helper tampilan ----------
    private fun bg(color: Int, r: Int, oval: Boolean = false) = GradientDrawable().apply {
        setColor(color)
        if (oval) shape = GradientDrawable.OVAL else cornerRadius = d(r).toFloat()
    }

    private fun tv(s: String, size: Float, bold: Boolean = false, color: Int = Color.WHITE) = TextView(this).apply {
        text = s; textSize = size * scale; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun dr(id: Int, color: Int): Drawable? = getDrawable(id)?.mutate()?.also { it.setTint(color) }

    private fun sysDim(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else 0
    }

    private fun clipRound(v: View, rDp: Int) {
        val r = d(rDp).toFloat()
        v.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, r)
            }
        }
        v.clipToOutline = true
    }

    private fun appLabel(pkg: String): String =
        runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
            .getOrDefault(pkg)

    private fun glass(): GradientDrawable = bg(Color.argb(205, 255, 255, 255), 26)

    // ---------- Latar belakang ----------
    private fun loadBg(): Bitmap? {
        val f = File(filesDir, "bg.jpg")
        if (!f.exists()) return null
        val dm = resources.displayMetrics
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        var s = 1
        while (o.outWidth / (s * 2) >= dm.widthPixels && o.outHeight / (s * 2) >= dm.heightPixels) s *= 2
        var b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        val blur = Prefs.blur(this)
        if (Build.VERSION.SDK_INT < 31 && blur > 0) {
            val k = 1 + blur / 2f
            b = Bitmap.createScaledBitmap(b, maxOf(1, (b.width / k).toInt()), maxOf(1, (b.height / k).toInt()), true)
        }
        return b
    }

    @Synchronized
    private fun cachedBg(): Bitmap? {
        val key = "${File(filesDir, "bg.jpg").lastModified()}-${Prefs.blur(this)}"
        if (key != bgKey) {
            val info = ActivityManager.MemoryInfo()
            (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            val low = info.totalMem < 3_500_000_000L
            bgCache = loadBg()?.let {
                if (low) Bitmap.createScaledBitmap(it, maxOf(1, it.width / 2), maxOf(1, it.height / 2), true)
                    .copy(Bitmap.Config.RGB_565, false) else it
            }
            bgKey = key
        }
        return bgCache
    }

    private fun applyBackground(root: FrameLayout) {
        val bmp = runCatching { cachedBg() }.getOrNull()
        if (bmp == null) {
            val a = if (Build.VERSION.SDK_INT >= 31) 190 else 238
            root.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.argb(a, 196, 60, 108), Color.argb(a, 170, 58, 100),
                    Color.argb(a, 108, 84, 138), Color.argb(a, 70, 90, 128)
                )
            )
            return
        }
        root.setBackgroundColor(Color.BLACK)
        val iv = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageBitmap(bmp)
            val r = Prefs.blur(this@ControlService) * 2f
            if (Build.VERSION.SDK_INT >= 31 && r > 0f)
                setRenderEffect(RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP))
        }
        root.addView(iv, FrameLayout.LayoutParams(-1, -1))
        root.addView(View(this).apply { setBackgroundColor(Color.argb(Prefs.dim(this@ControlService) * 255 / 100, 0, 0, 0)) },
            FrameLayout.LayoutParams(-1, -1))
    }

    // ---------- Panel ----------
    private fun showPanel(notif: Boolean): PanelRoot? {
        if (panel != null) return null
        refreshers.clear()
        spinViews.clear()
        brManual = false
        val dm = resources.displayMetrics
        val sv = ScrollView(this).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; isFillViewport = true }
        val sheet = FrameLayout(this)
        val root = PanelRoot(this, sheet, sv) { vy -> hidePanel(vy) }
        applyBackground(sheet)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnClickListener { hidePanel() }
        }
        sv.addView(col, FrameLayout.LayoutParams(-1, -2))

        val main = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(d(16), sysDim("status_bar_height") + d(10), d(16), 0)
        }
        main.addView(header(notif))
        main.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))

        val ns = NotifService.instance
        if (notif) {
            fillNotifications(col, ns)
            main.addView(notifFooter(ns))
        } else {
            fillControls(col)
        }

        val handle = View(this).apply {
            background = bg(Color.argb(190, 255, 255, 255), 3)
            setOnClickListener { hidePanel() }
        }
        main.addView(handle, LinearLayout.LayoutParams(d(120), d(5)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = d(12)
            bottomMargin = (if (landscape) 0 else sysDim("navigation_bar_height")) + d(6)
        })
        // Saat horizontal lebarnya dibatasi dan diletakkan di tengah.
        val width = if (landscape) minOf(dm.widthPixels, d(if (notif) 560 else 760)) else -1
        sheet.addView(main, FrameLayout.LayoutParams(width, -1, Gravity.CENTER_HORIZONTAL))

        val lp = WindowManager.LayoutParams(
            -1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // FLAG_HARDWARE_ACCELERATED penting: tanpa ini window overlay digambar lewat CPU dan layer GPU tidak jalan.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= 31 && !File(filesDir, "bg.jpg").exists()) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            lp.blurBehindRadius = 40
        }
        return runCatching {
            wm.addView(root, lp); panel = root
            watch(true)
            root
        }.getOrNull()
    }

    private fun hidePanel(velocity: Float = 0f) {
        val p = panel ?: return
        panel = null
        stopMedia()
        p.settle(false, velocity) {
            runCatching { wm.removeView(p) }
            if (panel == null) {
                watch(false)
                refreshers.clear()
                spinViews.clear()
                // Siapkan latar untuk pembukaan berikutnya di luar thread utama.
                Thread { runCatching { cachedBg() } }.start()
            }
        }
    }

    private fun stopMedia() {
        mediaTick?.let { handler.removeCallbacks(it) }
        mediaTick = null
    }

    private fun carrierName(): String = runCatching {
        (getSystemService(TELEPHONY_SERVICE) as TelephonyManager).networkOperatorName ?: ""
    }.getOrDefault("")

    private fun header(notif: Boolean): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(d(4), d(4), d(4), d(14))
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val carrier = if (notif) "" else carrierName()
        if (carrier.isNotEmpty()) left.addView(tv(carrier, 11f, false, Color.argb(220, 255, 255, 255)))
        val tl = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        val now = Date()
        tl.addView(tv(SimpleDateFormat("HH:mm", Locale.getDefault()).format(now), 28f).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        tl.addView(tv(SimpleDateFormat("EEE, d MMM", Locale.getDefault()).format(now), 13f).apply {
            setPadding(d(8), 0, 0, d(5))
        })
        left.addView(tl)
        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
        if (!notif) {
            val items = listOf(
                Pair(R.drawable.ic_edit, { openApp() }),
                Pair(R.drawable.ic_power, { hidePanel(); performGlobalAction(GLOBAL_ACTION_POWER_DIALOG); Unit }),
                Pair(R.drawable.ic_settings, { open(Settings.ACTION_SETTINGS) })
            )
            items.forEach { it0 ->
                val ic = ImageView(this).apply {
                    setImageResource(it0.first); setColorFilter(Color.WHITE); setPadding(d(8), d(8), d(8), d(8))
                    tapable(this, this, true) { it0.second() }
                }
                row.addView(ic, LinearLayout.LayoutParams(d(40), d(40)).apply { leftMargin = d(2) })
            }
        }
        return row
    }

    private fun openApp() {
        hidePanel()
        runCatching { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
        // ---------- Notifikasi ----------
    private fun plainCard(text: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = glass()
        setPadding(d(16), d(14), d(16), d(14))
        addView(tv(text, 14f, false, TXT))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = d(8) }
    }

    private fun fillNotifications(col: LinearLayout, ns: NotifService?) {
        val list = runCatching {
            ns?.activeNotifications?.filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
                ?.sortedByDescending { it.postTime }
        }.getOrNull()
        if (list == null) {
            col.addView(plainCard("Izin akses notifikasi belum aktif. Buka aplikasi Control Center → Izin Notifikasi."))
        } else if (list.isEmpty()) {
            col.addView(plainCard("Tidak ada notifikasi"))
        }
        list?.forEach { col.addView(notifCard(it, ns)) }
    }

    private fun notifCard(sbn: StatusBarNotification, ns: NotifService?): View {
        val n = sbn.notification
        val ex = n.extras
        val app = appLabel(sbn.packageName)
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = ex.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val big = ex.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glass()
            setPadding(d(14), d(12), d(8), d(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = d(8) }
        }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }

        val icon = ImageView(this).apply {
            setImageDrawable(appIcon(sbn.packageName))
        }
        clipRound(icon, 18)
        top.addView(icon, LinearLayout.LayoutParams(d(36), d(36)).apply { rightMargin = d(12) })

        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val l1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val tTitle = tv(if (title.isEmpty()) app else title, 14f, true, TXT).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }
        val tTime = tv(SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(sbn.postTime)), 11f, false, TXT2).apply {
            setPadding(d(8), 0, 0, 0)
        }
        l1.addView(tTitle, LinearLayout.LayoutParams(0, -2, 1f))
        l1.addView(tTime)
        val msg = tv(text, 13f, false, TXT2).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        texts.addView(l1)
        if (text.isNotEmpty()) texts.addView(msg)
        top.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))

        val pic: Drawable? = runCatching {
            ex.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)?.let { BitmapDrawable(resources, it) }
                ?: n.getLargeIcon()?.loadDrawable(this)
        }.getOrNull()
        if (pic != null) {
            val th = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageDrawable(pic) }
            clipRound(th, 12)
            top.addView(th, LinearLayout.LayoutParams(d(44), d(44)).apply { leftMargin = d(8) })
        }

        val chev = ImageView(this).apply {
            setImageResource(R.drawable.ic_chevron); setColorFilter(TXT2); setPadding(d(6), d(6), d(6), d(6))
        }
        top.addView(chev, LinearLayout.LayoutParams(d(36), d(36)).apply { leftMargin = d(2) })
        outer.addView(top)

        val detail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(d(48), d(6), d(8), 0)
        }
        detail.addView(tv(app, 11f, false, TXT2))
        val acts = n.actions
        if (acts != null && acts.isNotEmpty()) {
            val ar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, d(8), 0, 0) }
            acts.take(3).forEach { a ->
                val b = tv(a.title?.toString().orEmpty(), 12f, true, ACC).apply {
                    background = bg((ACC and 0x00FFFFFF) or 0x3C000000, 18)
                    setPadding(d(14), d(7), d(14), d(7)); maxLines = 1
                    setOnClickListener { runCatching { a.actionIntent?.send() }; hidePanel() }
                }
                ar.addView(b, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = d(8) })
            }
            detail.addView(ar)
        }
        outer.addView(detail)

        var open = false
        chev.setOnClickListener {
            open = !open
            msg.maxLines = if (open) 12 else 1
            msg.text = if (open) (big ?: text) else text
            detail.visibility = if (open) View.VISIBLE else View.GONE
            chev.rotation = if (open) 180f else 0f
        }

        fun openIt() {
            hidePanel()
            runCatching { n.contentIntent?.send() }
            if (n.flags and Notification.FLAG_AUTO_CANCEL != 0 && sbn.isClearable) {
                runCatching { ns?.cancelNotification(sbn.key) }
            }
        }
        if (sbn.isClearable) {
            swipeable(outer, { runCatching { ns?.cancelNotification(sbn.key) } }, { openIt() })
        } else {
            outer.setOnClickListener { openIt() }
        }
        return outer
    }

    private fun swipeable(v: View, onDismiss: () -> Unit, onClick: () -> Unit) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var x0 = 0f
        var y0 = 0f
        var start = 0f
        var drag = false
        var tracker: VelocityTracker? = null
        v.setOnTouchListener { view, e ->
            val raw = MotionEvent.obtain(e)
            raw.setLocation(e.rawX, e.rawY)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = e.rawX; y0 = e.rawY; drag = false
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain()
                    tracker?.addMovement(raw)
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(raw)
                    val dx = e.rawX - x0
                    if (!drag && abs(dx) > slop && abs(dx) > abs(e.rawY - y0)) {
                        drag = true
                        start = e.rawX
                        view.animate().cancel()
                        view.setLayerType(View.LAYER_TYPE_HARDWARE, null)
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (drag) {
                        view.translationX = e.rawX - start
                        view.alpha = 1f - minOf(1f, abs(view.translationX) / view.width) * 0.8f
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val up = e.actionMasked == MotionEvent.ACTION_UP
                    if (drag) {
                        tracker?.addMovement(raw)
                        tracker?.computeCurrentVelocity(1000)
                        val vx = tracker?.xVelocity ?: 0f
                        val tx = view.translationX
                        val fast = abs(vx) > d(600) && vx * tx > 0
                        if (up && (fast || abs(tx) > view.width / 3f)) {
                            val to = if (tx > 0) view.width.toFloat() else -view.width.toFloat()
                            view.animate().translationX(to).alpha(0f).setDuration(160)
                                .setInterpolator(DecelerateInterpolator())
                                .withEndAction { collapse(view, onDismiss) }.start()
                        } else {
                            view.animate().translationX(0f).alpha(1f).setDuration(200)
                                .setInterpolator(DecelerateInterpolator())
                                .withEndAction { view.setLayerType(View.LAYER_TYPE_NONE, null) }.start()
                        }
                    } else if (up && abs(e.rawX - x0) < slop && abs(e.rawY - y0) < slop) {
                        onClick()
                    }
                }
            }
            raw.recycle()
            true
        }
    }

    /** Tinggi kartu mengecil dulu, jadi kartu di bawahnya naik dengan halus. */
    private fun collapse(view: View, done: () -> Unit) {
        val lp = view.layoutParams as LinearLayout.LayoutParams
        val h = view.height
        val margin = lp.bottomMargin
        view.minimumHeight = 0
        ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 180
            addUpdateListener {
                val f = it.animatedValue as Float
                lp.height = maxOf(1, (h * f).toInt())
                lp.bottomMargin = (margin * f).toInt()
                view.layoutParams = lp
                if (f == 0f) {
                    view.post { (view.parent as? ViewGroup)?.removeView(view) }
                    done()
                }
            }
            start()
        }
    }

    private fun notifFooter(ns: NotifService?): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, d(10), 0, 0)
        }
        val set = tv("Pengaturan notifikasi", 13f).apply {
            background = bg(Color.argb(110, 0, 0, 0), 22)
            setPadding(d(18), d(12), d(18), d(12))
            setOnClickListener { open("android.settings.NOTIFICATION_SETTINGS") }
        }
        val clear = tv("Hapus", 13f).apply {
            background = bg(Color.argb(110, 0, 0, 0), 22)
            setPadding(d(22), d(12), d(22), d(12))
            setOnClickListener { runCatching { ns?.cancelAllNotifications() }; hidePanel() }
        }
        row.addView(set)
        row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        row.addView(clear)
        return row
    }
        // ---------- Control center ----------
    private fun isOn(id: String): Boolean = runCatching {
        when (id) {
            "wifi" -> (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager).isWifiEnabled
            "bt" -> BluetoothAdapter.getDefaultAdapter()?.isEnabled == true
            "airplane" -> Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
            "location" -> Settings.Secure.getInt(contentResolver, Settings.Secure.LOCATION_MODE, 0) != 0
            "dnd" -> (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).currentInterruptionFilter !=
                NotificationManager.INTERRUPTION_FILTER_ALL
            "battery" -> (getSystemService(POWER_SERVICE) as PowerManager).isPowerSaveMode
            "rotate" -> Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
            "flash" -> torchOn
            "nfc" -> NfcAdapter.getDefaultAdapter(this)?.isEnabled == true
            "data" -> Settings.Global.getInt(contentResolver, "mobile_data", 0) == 1
            "hotspot" -> hotspotOn()
            "sound" -> (getSystemService(AUDIO_SERVICE) as AudioManager).ringerMode == AudioManager.RINGER_MODE_NORMAL
            else -> false
        }
    }.getOrDefault(false)

    /** Kotak/lingkaran tombol. id != null -> status aktif dibaca otomatis. */
    private fun box(icon: Int, id: String?, oval: Boolean, r: Int, iconDp: Int = 26): FrameLayout {
        val f = FrameLayout(this)
        val img = ImageView(this).apply {
            setImageResource(icon)
            layoutParams = FrameLayout.LayoutParams(d(iconDp), d(iconDp), Gravity.CENTER)
        }
        f.addView(img)
        if (id != null) spinViews[id] = img
        if (id != null) {
            val st: () -> Unit = {
                val a = isOn(id)
                f.background = bg(if (a) Color.WHITE else Color.argb(120, 255, 255, 255), r, oval)
                img.setColorFilter(if (a) ACC else TXT)
            }
            refreshers.add(st); st()
        } else {
            f.background = bg(Color.argb(120, 255, 255, 255), r, oval)
            img.setColorFilter(TXT)
        }
        return f
    }

    private fun pill(icon: Int, id: String, label: String): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(d(12), 0, d(10), 0)
        }
        val cir = FrameLayout(this)
        val img = ImageView(this).apply {
            setImageResource(icon)
            layoutParams = FrameLayout.LayoutParams(d(20), d(20), Gravity.CENTER)
        }
        cir.addView(img)
        spinViews[id] = img
        val tx = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val t1 = tv(label, 13f, true, TXT)
        val t2 = tv("", 11f, false, TXT2)
        tx.addView(t1); tx.addView(t2)
        row.addView(cir, LinearLayout.LayoutParams(d(36), d(36)))
        row.addView(tx, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = d(10) })
        val st: () -> Unit = {
            val a = isOn(id)
            row.background = bg(if (a) Color.WHITE else Color.argb(120, 255, 255, 255), 32)
            cir.background = bg(if (a) ACC else Color.argb(60, 0, 0, 0), 0, true)
            img.setColorFilter(if (a) Color.WHITE else TXT)
            t2.text = if (a) "Aktif" else "Mati"
        }
        refreshers.add(st); st()
        row.setOnClickListener { onTile(id) }
        return row
    }

    private fun fillControls(col: LinearLayout) {
        val gap = d(10)

        // Baris atas: jam, kamera, cast
        val rowA = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        rowA.addView(box(R.drawable.ic_clock, null, false, 22).apply {
            tapable(this, getChildAt(0), true) { open("android.intent.action.SHOW_ALARMS") }
        }, LinearLayout.LayoutParams(d(64), d(64)))
        rowA.addView(box(R.drawable.ic_camera, null, false, 22).apply {
            tapable(this, getChildAt(0), true) { open("android.media.action.STILL_IMAGE_CAMERA") }
        }, LinearLayout.LayoutParams(d(64), d(64)).apply { leftMargin = gap })
        val cast = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = bg(Color.argb(120, 255, 255, 255), 22)
            setPadding(d(14), 0, d(12), 0)
        }
        val castIc = ImageView(this).apply { setImageResource(R.drawable.ic_cast); setColorFilter(TXT) }
        cast.addView(castIc, LinearLayout.LayoutParams(d(26), d(26)))
        tapable(cast, castIc, true) { open("android.settings.CAST_SETTINGS") }
        val ct = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ct.addView(tv("Cast layar", 13f, true, TXT))
        ct.addView(tv("Cermin layar", 11f, false, TXT2))
        cast.addView(ct, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = d(10) })
        rowA.addView(cast, LinearLayout.LayoutParams(0, d(64), 1f).apply { leftMargin = gap })
        col.addView(rowA)

        // Kartu media
        col.addView(mediaCard())

        // Blok tengah: kiri (senter, rotasi, BT, Wi-Fi), kanan (2 slider + 2 tombol bulat)
        val mid = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sq = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sq.addView(box(R.drawable.ic_flash, "flash", false, 22).apply { setOnClickListener { onTile("flash") } },
            LinearLayout.LayoutParams(0, d(64), 1f))
        sq.addView(box(R.drawable.ic_rotate, "rotate", false, 22).apply { setOnClickListener { onTile("rotate") } },
            LinearLayout.LayoutParams(0, d(64), 1f).apply { leftMargin = gap })
        left.addView(sq)
        left.addView(pill(R.drawable.ic_bt, "bt", "Bluetooth"), LinearLayout.LayoutParams(-1, d(64)).apply { topMargin = gap })
        left.addView(pill(R.drawable.ic_wifi, "wifi", "Wi-Fi"), LinearLayout.LayoutParams(-1, d(64)).apply { topMargin = gap })
        mid.addView(left, LinearLayout.LayoutParams(0, -2, 5f))

        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val br = runCatching { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(128)
        val fill = Prefs.slider(this)
        val onFill = if (Color.red(fill) * 3 + Color.green(fill) * 6 + Color.blue(fill) < 1500) Color.WHITE else TXT
        val bSlider = SliderView(this, true).apply {
            max = 255; progress = br; fillColor = fill; icon = dr(R.drawable.ic_display, onFill)
            onChange = { v -> setBrightness(v) }
        }
        val vSlider = SliderView(this, true).apply {
            max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            progress = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            fillColor = fill; icon = dr(R.drawable.ic_sound, onFill)
            onChange = { v -> runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0) } }
        }
        for ((slider, btnId, btnIcon) in listOf(
            Triple(bSlider, "dnd", R.drawable.ic_dnd),
            Triple(vSlider, "sound", R.drawable.ic_sound)
        )) {
            val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; clipChildren = false }
            c.addView(slider, LinearLayout.LayoutParams(-1, d(138)))
            c.addView(box(btnIcon, btnId, true, 0, 24).apply { setOnClickListener { onTile(btnId) } },
                LinearLayout.LayoutParams(d(56), d(56)).apply { topMargin = d(14) })
            mid.addView(c, LinearLayout.LayoutParams(0, -2, 2f).apply { leftMargin = gap })
        }
        mid.clipChildren = false
        col.clipChildren = false
        (col.parent as ViewGroup).clipChildren = false
        (col.parent.parent as? ViewGroup)?.clipChildren = false
        col.addView(mid)

        // Grid tombol bulat (sesuai pilihan di aplikasi)
        col.addView(View(this), LinearLayout.LayoutParams(-1, d(10)))
        val tiles = Prefs.tiles(this).mapNotNull { Tiles.get(it) }.filter { it.id !in Tiles.fixed }
        tiles.chunked(4).forEach { chunk ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (i in 0 until 4) {
                val cell = FrameLayout(this)
                chunk.getOrNull(i)?.let { t ->
                    cell.addView(box(t.icon, t.id, true, 0, 24).apply { setOnClickListener { onTile(t.id) } },
                        FrameLayout.LayoutParams(d(56), d(56), Gravity.CENTER))
                }
                row.addView(cell, LinearLayout.LayoutParams(0, d(68), 1f))
            }
            col.addView(row)
        }
        col.addView(shortcutCard())
        if (landscape) splitColumns(col, mid)
    }

    /** Mode horizontal: kontrol utama di kiri, tombol dan pintasan di kanan. */
    private fun splitColumns(col: LinearLayout, lastLeft: View) {
        val kids = (0 until col.childCount).map { col.getChildAt(it) }
        val cut = col.indexOfChild(lastLeft) + 1
        col.removeAllViews()
        col.orientation = LinearLayout.HORIZONTAL
        for ((i, part) in listOf(kids.take(cut), kids.drop(cut)).withIndex()) {
            val side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false }
            part.forEach { side.addView(it) }
            col.addView(side, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i == 1) leftMargin = d(20) })
        }
    }

    private fun shortcutCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg(Color.argb(120, 255, 255, 255), 26)
            setPadding(d(8), d(10), d(8), d(10))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = d(10); bottomMargin = d(8) }
        }
        card.addView(tv("Pintasan", 13f, true, TXT).apply { setPadding(d(8), 0, 0, d(8)) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val apps = Prefs.shortcuts(this).filter { packageManager.getLaunchIntentForPackage(it) != null }
        for (i in 0 until Prefs.MAX_SHORTCUTS) {
            val pkg = apps.getOrNull(i)
            val cell = FrameLayout(this)
            val item: View = if (pkg != null) ImageView(this).apply {
                setImageDrawable(appIcon(pkg))
                contentDescription = appLabel(pkg)
                tapable(this, this, true) { launch(pkg) }
            } else tv("+", 22f, false, TXT).apply {
                gravity = Gravity.CENTER
                background = bg(Color.argb(120, 255, 255, 255), 0, true)
                contentDescription = "Tambah pintasan"
                tapable(this, this, true) { openApp() }
            }
            cell.addView(item, FrameLayout.LayoutParams(d(48), d(48), Gravity.CENTER))
            row.addView(cell, LinearLayout.LayoutParams(0, d(52), 1f))
        }
        card.addView(row)
        return card
    }

    private fun launch(pkg: String) {
        hidePanel()
        runCatching { startActivity(packageManager.getLaunchIntentForPackage(pkg)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    private var brPending = -1
    private var brScheduled = false
    private var brManual = false
    private val brRun = Runnable {
        brScheduled = false
        val v = brPending
        if (v < 0) return@Runnable
        runCatching {
            if (!brManual) {
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                brManual = true
            }
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, v.coerceIn(1, 255))
        }
    }

    /** Menulis ke sistem tiap gerakan jari itu berat (IPC + database). Digabung maksimal 1x per 40 ms. */
    private fun setBrightness(v: Int) {
        if (!Settings.System.canWrite(this)) {
            if (!warnedWrite) {
                warnedWrite = true
                Toast.makeText(this, "Aktifkan izin ubah pengaturan di aplikasi Control Center", Toast.LENGTH_LONG).show()
            }
            return
        }
        brPending = v
        if (!brScheduled) { brScheduled = true; handler.postDelayed(brRun, 40) }
    }
        // ---------- Kartu media ----------
    private fun fmt(sec: Int) = String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)

    private fun findController(): MediaController? = runCatching {
        val msm = getSystemService(MEDIA_SESSION_SERVICE) as MediaSessionManager
        val l = msm.getActiveSessions(ComponentName(this, NotifService::class.java))
        l.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: l.firstOrNull()
    }.getOrNull()

    private fun mediaCard(): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg(Color.argb(215, 38, 38, 42), 26)
            setPadding(d(16), d(12), d(16), d(8))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = d(10); bottomMargin = d(10) }
        }
        val soft = Color.argb(180, 255, 255, 255)
        val src = tv("Output media", 10f, false, soft)
        val title = tv("Tidak ada media", 15f, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val artist = tv("", 12f, false, soft).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val seek = SliderView(this, false).apply {
            thumb = true; trackColor = Color.argb(80, 255, 255, 255); fillColor = Color.WHITE
        }
        val tl = tv("0:00", 10f, false, soft)
        val tr = tv("0:00", 10f, false, soft)
        val times = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        times.addView(tl, LinearLayout.LayoutParams(0, -2, 1f))
        times.addView(tr)

        fun mkBtn(res: Int, size: Int): ImageView = ImageView(this).apply {
            setImageResource(res); setColorFilter(Color.WHITE)
            setPadding(d(6), d(6), d(6), d(6))
            layoutParams = LinearLayout.LayoutParams(d(size), d(size)).apply { leftMargin = d(14); rightMargin = d(14) }
        }
        val prev = mkBtn(R.drawable.ic_prev, 44)
        val play = mkBtn(R.drawable.ic_play, 52)
        val next = mkBtn(R.drawable.ic_next, 44)
        val ctr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        ctr.addView(prev); ctr.addView(play); ctr.addView(next)

        card.addView(src); card.addView(title); card.addView(artist)
        card.addView(seek, LinearLayout.LayoutParams(-1, d(22)).apply { topMargin = d(6) })
        card.addView(times); card.addView(ctr)

        mc = findController()

        var shownPlaying: Boolean? = null
        fun setPlayIcon(p: Boolean) {
            if (shownPlaying == p) return
            shownPlaying = p
            play.setImageResource(if (p) R.drawable.ic_pause else R.drawable.ic_play)
        }

        fun upd() {
            val c = mc
            if (c == null) {
                title.text = "Tidak ada media"; artist.text = ""
                seek.max = 1; seek.progress = 0; tl.text = "0:00"; tr.text = "0:00"
                setPlayIcon(false)
                return
            }
            val md = c.metadata
            val st = c.playbackState
            src.text = appLabel(c.packageName)
            title.text = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: appLabel(c.packageName)
            artist.text = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: ""
            val playing = st?.state == PlaybackState.STATE_PLAYING
            setPlayIcon(playing)
            val durS = ((md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L) / 1000L).toInt()
            var pos = st?.position ?: 0L
            if (playing && st != null) {
                pos += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
            }
            val posS = (pos / 1000L).toInt().coerceAtLeast(0)
            if (!seek.dragging) {
                seek.max = if (durS > 0) durS else 1
                seek.progress = if (durS > 0) posS else 0
                tl.text = fmt(posS)
            }
            tr.text = if (durS > 0) fmt(durS) else ""
        }

        seek.onChange = { v -> tl.text = fmt(v) }
        seek.onCommit = { v -> runCatching { mc?.transportControls?.seekTo(v * 1000L) } }
        tapable(prev, prev) { runCatching { mc?.transportControls?.skipToPrevious() }; handler.postDelayed({ upd() }, 300) }
        tapable(next, next) { runCatching { mc?.transportControls?.skipToNext() }; handler.postDelayed({ upd() }, 300) }
        tapable(play, play) {
            val c = mc
            if (c != null) {
                runCatching {
                    if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause()
                    else c.transportControls.play()
                }
                handler.postDelayed({ upd() }, 250)
            }
        }

        val tick = object : Runnable {
            override fun run() {
                if (panel == null) return
                upd()
                handler.postDelayed(this, 1000)
            }
        }
        mediaTick = tick
        upd()
        handler.postDelayed(tick, 1000)
        return card
    }

    // ---------- Aksi tombol ----------
    // Aksi yang tidak menutup panel jalan langsung; sisanya ditunda sebentar supaya putarannya kelihatan.
    private val instant = setOf("flash", "rotate", "sound", "wifi", "bt", "hotspot")

    private fun onTile(id: String) {
        feedback(id)
        if (id in instant) runTile(id) else handler.postDelayed({ runTile(id) }, SPIN_DELAY)
    }

    private fun runTile(id: String) {
        when (id) {
            "flash" -> runCatching {
                val cm = getSystemService(CAMERA_SERVICE) as CameraManager
                val cid = cm.cameraIdList.first { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
                torchOn = !torchOn
                cm.setTorchMode(cid, torchOn)
            }
            "rotate" -> {
                if (Settings.System.canWrite(this)) {
                    val cur = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0)
                    Settings.System.putInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1 - cur)
                    Toast.makeText(this, if (cur == 0) "Rotasi otomatis aktif" else "Rotasi dikunci", Toast.LENGTH_SHORT).show()
                } else open("android.settings.DISPLAY_SETTINGS")
            }
            "sound" -> runCatching {
                val am = getSystemService(AUDIO_SERVICE) as AudioManager
                am.ringerMode = if (am.ringerMode == AudioManager.RINGER_MODE_NORMAL)
                    AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_NORMAL
            }
            "wifi" -> {
                @Suppress("DEPRECATION")
                val ok = runCatching {
                    val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                    wm.setWifiEnabled(!wm.isWifiEnabled)
                }.getOrDefault(false)
                if (!ok) open("android.settings.WIFI_SETTINGS")
            }
            "bt" -> {
                @Suppress("DEPRECATION", "MissingPermission")
                val ok = runCatching {
                    val bt = BluetoothAdapter.getDefaultAdapter()!!
                    if (bt.isEnabled) bt.disable() else bt.enable()
                }.getOrDefault(false)
                if (!ok) open("android.settings.BLUETOOTH_SETTINGS")
            }
            "data" -> toggleData()
            "hotspot" -> toggleHotspot()
            else -> open(Tiles.get(id)?.action ?: Settings.ACTION_SETTINGS)
        }
        refreshLater()
    }

    private fun open(action: String) {
        hidePanel()
        try {
            startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }
}
