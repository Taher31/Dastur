package com.shenava.offlineasr.assistant

import android.Manifest
import android.app.role.RoleManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.EditorInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.shenava.offlineasr.MainActivity
import com.shenava.offlineasr.R
import com.shenava.offlineasr.assistant.ai.AiPrefs
import com.shenava.offlineasr.assistant.ai.AiSettingsActivity
import com.shenava.offlineasr.assistant.ai.AnalyzeOutcome
import com.shenava.offlineasr.assistant.ai.LlmHost
import com.shenava.offlineasr.databinding.ActivityAssistantBinding

class AssistantActivity : AppCompatActivity() {
    private lateinit var ui: ActivityAssistantBinding
    private lateinit var panel: OrganizerPanel
    private lateinit var recorder: CommandRecorder
    private lateinit var player: LocalMusic
    private lateinit var phone: PhoneActions
    private val engine = CommandEngine()
    private val clock by lazy { ClockActions(this, ::report) }
    private var prefix = ""
    private var recording = false
    private var modelBusy = false
    private var query: String? = null
    private var lastCommand: String? = null // previous draft, for «نه، ساعت پنج» corrections
    private var arrivalName: String? = null
    private val ringAnimators = mutableListOf<android.animation.Animator>()
    private val locationPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) locateForArrival() else {
            report("اجازهٔ مکان داده نشد؛ یادآوری ورود فعال نشد.")
            manualFallback()
        }
    }
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startVoice() else report("بدون دسترسی میکروفون می‌توانی درخواستت را بنویسی.")
    }
    private val audio = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            query?.let(player::play)
        } else {
            report("دسترسی به فهرست آهنگ‌ها داده نشد؛ یک فایل صوتی انتخاب کن.")
            audioPicker.launch(arrayOf("audio/*"))
        }
        query = null
    }
    private val audioPicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) player.playUri(uri)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        ui = ActivityAssistantBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        panel = OrganizerPanel(this, ui, ::report)
        phone = PhoneActions(this, ::report, panel::add)
        player = LocalMusic(this, ::report)
        recorder = CommandRecorder(this, ::report, { text ->
            resetVoice()
            ui.command.setText(text)
            submit()
        }, { resetVoice(); report(it) })
        ui.run.setOnClickListener { submit() }
        ui.command.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_SEND) { submit(); true } else false
        }
        ui.mic.setOnClickListener {
            if (modelBusy) {
                report("در حال تحلیل با مدل محلی هستم؛ برای لغو، «لغو» را بزن.")
                return@setOnClickListener
            }
            if (recording) {
                ui.mic.isEnabled = false
                recorder.stop()
                report("در حال تشخیص…")
            } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startVoice()
            else microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
        ui.cancel.setOnClickListener { cancel() }
        ui.tools.setOnClickListener { cancel(); startActivity(Intent(this, MainActivity::class.java)) }
        ui.settings.setOnClickListener { settings() }
        ui.tvToday.text = java.time.LocalDate.now().displayDate()
        for (chip in listOf(ui.chip1, ui.chip2, ui.chip3, ui.chip4, ui.chip5)) {
            chip.setOnClickListener {
                if (recording || modelBusy) return@setOnClickListener
                ui.command.setText(chip.text)
                ui.command.setSelection(ui.command.text.length)
                submit()
            }
        }
        openList(state?.getString("list") ?: intent.getStringExtra("list"))
    }

    /** Soft pulsing rings around the gold mic button while the microphone is open. */
    private fun animateRings(active: Boolean) {
        ringAnimators.forEach { it.cancel() }
        ringAnimators.clear()
        val rings = listOf(ui.micRing to 0L, ui.micRing2 to 420L)
        if (!active) {
            for ((v, _) in rings) {
                v.alpha = 0f
                v.scaleX = 1f
                v.scaleY = 1f
            }
            return
        }
        for ((v, delay) in rings) {
            v.scaleX = 0.85f
            v.scaleY = 0.85f
            val set = android.animation.AnimatorSet()
            set.playTogether(
                android.animation.ObjectAnimator.ofFloat(v, android.view.View.SCALE_X, 0.85f, 1.18f),
                android.animation.ObjectAnimator.ofFloat(v, android.view.View.SCALE_Y, 0.85f, 1.18f),
                android.animation.ObjectAnimator.ofFloat(v, android.view.View.ALPHA, 0.9f, 0f),
            )
            set.duration = 1500
            set.startDelay = delay
            set.interpolator = android.view.animation.DecelerateInterpolator()
            set.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (recording) {
                        set.startDelay = 0
                        set.start()
                    }
                }
            })
            ringAnimators.add(set)
            set.start()
        }
    }

    private fun openList(name: String?) {
        ListKind.entries.find { it.name == name }?.let { panel.show(it) }
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openList(intent.getStringExtra("list"))
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("list", panel.selected.name)
        super.onSaveInstanceState(outState)
    }
    override fun onResume() {
        super.onResume()
        panel.show()
        refreshDeviceAlarm()
    }
    override fun onStop() {
        if (recording) cancel()
        super.onStop()
    }
    override fun onDestroy() {
        if (modelBusy) LlmHost.cancel()
        recorder.close()
        player.close()
        super.onDestroy()
    }

    private fun startVoice() {
        player.beforeRecording()
        recording = true
        ui.command.isEnabled = false
        ui.run.isEnabled = false
        ui.mic.setImageResource(R.drawable.ic_stop)
        ui.mic.contentDescription = getString(R.string.assist_stop_command)
        animateRings(true)
        report("می‌شنوم… بعد از صحبت، دکمه را دوباره بزن.")
        recorder.start()
    }
    private fun resetVoice() {
        recording = false
        ui.command.isEnabled = true
        ui.run.isEnabled = true
        ui.mic.isEnabled = true
        ui.mic.setImageResource(R.drawable.ic_mic)
        ui.mic.contentDescription = getString(R.string.assist_speech)
        animateRings(false)
    }
    private fun cancel() {
        if (modelBusy) LlmHost.cancel()
        recorder.cancel()
        resetVoice()
        prefix = ""
        ui.command.text.clear()
        report("لغو شد.")
    }
    private fun report(message: String) { ui.status.text = message }
    private fun confirm(message: String, run: () -> Unit) {
        AlertDialog.Builder(this).setMessage(message).setNegativeButton("لغو", null)
            .setPositiveButton("تأیید") { _, _ -> run() }.show()
    }

    private fun submit() {
        if (recording || modelBusy) return
        val typed = ui.command.text.toString().trim()
        if (typed.isEmpty()) return
        // «نه، ساعت پنج» revises the previous draft instead of starting a new command.
        val text = if (prefix.isEmpty()) lastCommand?.let { Revision.revise(it, typed) } ?: typed else typed
        val plan = engine.parse(text, prefix)
        prefix = ""
        ui.command.text.clear()
        report(if (text != typed) "$text" else text)
        lastCommand = if (plan is Plan.Show || plan is Plan.Control || plan is Plan.Music) lastCommand else text
        // Rules answer first. Only a request no rule understands may go to the local model.
        if (plan is Plan.Ask && plan.kind == AskKind.UNKNOWN && AiPrefs.enabled(this)) {
            runModel(text)
            return
        }
        handlePlan(plan)
    }

    /** Alarm confirmation: internal alarm (works for any date) or the phone's own clock app. */
    private fun alarmChoice(at: java.time.LocalDateTime) {
        AlertDialog.Builder(this)
            .setMessage("زنگ برای ${at.display()}؟")
            .setPositiveButton("ثبت") { _, _ -> clock.alarm(at) }
            .setNeutralButton("ساعت گوشی") { _, _ -> clock.systemAlarm(at) }
            .setNegativeButton("لغو", null)
            .show()
    }

    private fun refreshDeviceAlarm() {
        val info = runCatching { getSystemService(android.app.AlarmManager::class.java)?.nextAlarmClock }.getOrNull()
        val whenText = info?.let {
            java.time.LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(it.triggerTime), java.time.ZoneId.systemDefault()
            ).display()
        }
        if (whenText == null) {
            ui.tvNextAlarm.visibility = android.view.View.GONE
        } else {
            ui.tvNextAlarm.visibility = android.view.View.VISIBLE
            ui.tvNextAlarm.text = "زنگ بعدی گوشی: $whenText"
        }
    }

    private fun runModel(text: String) {
        if (LlmHost.isBusy) {
            report(getString(R.string.ai_testing))
            return
        }
        modelBusy = true
        ui.command.isEnabled = false
        ui.run.isEnabled = false
        ui.mic.isEnabled = false
        report(getString(R.string.ai_analyzing_status))
        LlmHost.analyze(
            request = text,
            timeoutMs = 45_000L,
            onPhase = { phase -> if (!isDestroyed) report(phase) },
            onDone = { outcome ->
                if (!isDestroyed) {
                    modelBusy = false
                    ui.command.isEnabled = true
                    ui.run.isEnabled = true
                    ui.mic.isEnabled = true
                    onModelDone(outcome)
                }
            },
        )
    }

    private fun onModelDone(outcome: AnalyzeOutcome) {
        when (outcome) {
            is AnalyzeOutcome.Parsed -> {
                report(getString(R.string.ai_plan_source, outcome.millis.toInt()))
                handlePlan(outcome.plan)
            }
            is AnalyzeOutcome.Unrecognized -> report(getString(R.string.ai_unknown))
            is AnalyzeOutcome.Failed -> report(
                "تحلیل با مدل محلی ممکن نشد: ${outcome.reason}\nفرمان را با مثال «فردا ساعت هفت صبح بیدارم کن» دوباره بگو."
            )
            AnalyzeOutcome.Cancelled -> report(getString(R.string.ai_cancelled))
        }
    }

    private fun handlePlan(plan: Plan) {
        when (plan) {
            is Plan.Ask -> { prefix = plan.prefix; report(plan.question) }
            is Plan.Timer -> confirm("تایمر ${plan.seconds / 60} دقیقه و ${plan.seconds % 60} ثانیه؟") { clock.timer(plan.seconds) }
            is Plan.Alarm -> alarmChoice(plan.at)
            is Plan.Weekly -> confirm(
                "زنگ هفتگی ${plan.days.joinToString("، ") { ClockParser.dayName(it) }} ساعت ${"%02d:%02d".format(plan.hour, plan.minute)}؟"
            ) { clock.weekly(plan) }
            is Plan.Music -> {
                val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
                    else Manifest.permission.READ_EXTERNAL_STORAGE
                if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) player.play(plan.query)
                else { query = plan.query; audio.launch(permission) }
            }
            Plan.Control.CANCEL -> cancel()
            Plan.Control.NEXT -> player.next()
            Plan.Control.PAUSE -> player.pause()
            Plan.Control.RESUME -> player.resume()
            is Plan.Show -> panel.show(plan.list)
            is Plan.Add -> {
                val summary = plan.items.joinToString("، ") + (plan.due?.let { "\n" + it.display() } ?: "")
                confirm("ثبت در ${plan.list.title}\n$summary") { panel.add(plan) }
            }
            is Plan.Contact -> confirm("ثبت ${plan.name} با شماره ${plan.number}؟") { phone.insert(plan) }
            is Plan.Draft -> phone.compose(plan)
            is Plan.Quantity -> panel.adjustQuantity(plan.item, plan.quantity)
            is Plan.Remove -> panel.removeItem(plan.list, plan.item)
            is Plan.OnArrival -> handleArrival(plan.place)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Optional arrival reminder (Play services geofence, manual shortcut when unavailable)
    // ---------------------------------------------------------------------------------------------

    private fun handleArrival(place: String) {
        val store = PlaceStore(this)
        store.find(place)?.let { activatePlace(it); return }
        val saved = store.all()
        val options = ArrayList<String>()
        options.add("ذخیرهٔ موقعیت فعلی به نام «$place»")
        saved.forEach { options.add("استفاده از مکان ذخیره‌شدهٔ «${it.name}»") }
        AlertDialog.Builder(this).setTitle("مکان «$place» ذخیره نشده")
            .setItems(options.toTypedArray()) { _, i ->
                if (i == 0) {
                    arrivalName = place
                    val serviceError = Geofences.playServicesError(this)
                    if (serviceError != null) {
                        report(serviceError)
                        manualFallback()
                    } else if (Geofences.locationDisabled(this)) {
                        report("سرویس مکان گوشی خاموش است.")
                        manualFallback()
                    } else if (!Geofences.hasLocation(this)) {
                        locationPermission.launch(
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                        )
                    } else {
                        locateForArrival()
                    }
                } else {
                    activatePlace(saved[i - 1])
                }
            }
            .setNegativeButton("لغو", null).show()
    }

    @android.annotation.SuppressLint("MissingPermission") // Geofences.hasLocation() was checked before calling
    private fun locateForArrival() {
        val name = arrivalName ?: return
        report("در حال گرفتن موقعیت فعلی…")
        val client = LocationServices.getFusedLocationProviderClient(this)
        val token = CancellationTokenSource()
        runCatching {
            client.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, token.token)
        }.onSuccess { task ->
            task.addOnSuccessListener { location ->
                if (location == null) {
                    report("موقعیت فعلی پیدا نشد؛ کنار پنجره یا بیرون دوباره امتحان کن.")
                    return@addOnSuccessListener
                }
                chooseRadiusThenSave(name, location.latitude, location.longitude)
            }.addOnFailureListener { e ->
                report("گرفتن موقعیت ممکن نشد: ${e.localizedMessage}")
                manualFallback()
            }
        }.onFailure { manualFallback() }
    }

    private fun chooseRadiusThenSave(name: String, lat: Double, lng: Double) {
        val labels = arrayOf("۱۰۰ متر", "۱۵۰ متر (پیشنهادی)", "۳۰۰ متر", "۵۰۰ متر")
        val radii = floatArrayOf(100f, 150f, 300f, 500f)
        AlertDialog.Builder(this).setTitle("شعاع محدودهٔ «$name»")
            .setItems(labels) { _, i -> savePlace(name, lat, lng, radii[i]) }
            .setNegativeButton("لغو", null).show()
    }

    private fun savePlace(name: String, lat: Double, lng: Double, radius: Float) {
        val store = PlaceStore(this)
        val place = store.find(name)?.copy(lat = lat, lng = lng, radius = radius)
            ?: SavedPlace(java.util.UUID.randomUUID().toString(), name, lat, lng, radius)
        store.save(place)
        activatePlace(place)
    }

    private fun activatePlace(place: SavedPlace) {
        report("در حال ثبت محدودهٔ «${place.name}»…")
        Geofences.register(this, place) { error ->
            if (!isDestroyed) {
                if (error != null) {
                    report("ثبت محدودهٔ مکانی ممکن نشد: $error")
                    manualFallback()
                } else {
                    val extra = if (!Geofences.hasBackground(this)) {
                        "\nبرای کار در پس‌زمینه، در تنظیمات برنامه مجوز مکان را «همیشه» کن."
                    } else ""
                    report("وقتی به «${place.name}» (شعاع ${place.radius.toInt()} متر) برسی و خرید باز باشد، اعلان لیست خرید می‌آید.$extra")
                }
            }
        }
    }

    private fun manualFallback() {
        AlertDialog.Builder(this).setTitle("میان‌بر دستی خرید")
            .setMessage("محدودهٔ مکانی فعال نشد. می‌توانی میان‌بر «لیست خرید» را به صفحهٔ اصلی اضافه کنی تا با یک لمس باز شود.")
            .setPositiveButton("افزودن میان‌بر") { _, _ -> addShoppingShortcut() }
            .setNegativeButton("باشه", null).show()
    }

    private fun addShoppingShortcut() {
        val manager = getSystemService(android.content.pm.ShortcutManager::class.java) ?: return
        if (!manager.isRequestPinShortcutSupported) {
            report("افزودن میان‌بر در این گوشی ممکن نیست.")
            return
        }
        val intent = Intent(this, AssistantActivity::class.java).setAction(Intent.ACTION_VIEW)
            .putExtra("list", ListKind.SHOPPING.name)
        val shortcut = android.content.pm.ShortcutInfo.Builder(this, "shopping")
            .setShortLabel("لیست خرید")
            .setLongLabel("لیست خرید دستور")
            .setIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_audiotrack))
            .setIntent(intent)
            .build()
        runCatching { manager.requestPinShortcut(shortcut, null) }
            .onFailure { report("افزودن میان‌بر ممکن نشد.") }
        report("اگر تأیید کنی، میان‌بر خرید به صفحهٔ اصلی اضافه می‌شود.")
    }

    private fun settings() {
        val prefs = getSharedPreferences("access", MODE_PRIVATE)
        val active = prefs.getBoolean("follow", false)
        val choices = arrayOf("زنگ‌های داخلی دستیار", "انتخاب دستیار پیش‌فرض",
            if (active) "توقف بررسی اعلان واتساپ" else "بررسی اعلان واتساپ", "دسترسی اعلان‌ها در اندروید",
            "مدل محلی (Qwen3-0.6B)", "ارسال روزانه فایل در تلگرام")
        AlertDialog.Builder(this).setItems(choices) { _, i ->
            when (i) {
                0 -> startActivity(Intent(this, AlarmListActivity::class.java))
                1 -> {
                    if (Build.VERSION.SDK_INT >= 29) {
                        val roles = getSystemService(RoleManager::class.java)!!
                        if (roles.isRoleHeld(RoleManager.ROLE_ASSISTANT)) report("دستیار پیش‌فرض هستی.")
                        else if (roles.isRoleAvailable(RoleManager.ROLE_ASSISTANT))
                            open(roles.createRequestRoleIntent(RoleManager.ROLE_ASSISTANT))
                        else report("برای دسترسی سریع، کاشی دستیار را به تنظیمات سریع اضافه کن.")
                    } else open(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                }
                2 -> if (active) {
                    prefs.edit().putBoolean("follow", false).apply()
                    panel.show()
                    report("بررسی متوقف شد. مجوز سیستم را هم می‌توانی در تنظیمات لغو کنی.")
                } else if (Build.VERSION.SDK_INT >= 28) confirm(
                    "اندروید دسترسی به همه اعلان‌ها می‌دهد. دستیار فقط اعلان پیام خصوصی واتساپ را برای شماره پیگیری‌شده بررسی می‌کند. متن اعلان ذخیره نمی‌شود. نتیجه ممکن است ناقص باشد."
                ) {
                    prefs.edit().putBoolean("follow", true).apply()
                    open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } else report("این قابلیت به اندروید ۹ یا جدیدتر نیاز دارد.")
                3 -> open(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                4 -> open(Intent(this, AiSettingsActivity::class.java))
                5 -> open(Intent(this, com.shenava.offlineasr.telegram.TelegramActivity::class.java))
            }
        }.show()
    }
    private fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { report("این تنظیم در دستگاه در دسترس نیست.") }
    }
}
