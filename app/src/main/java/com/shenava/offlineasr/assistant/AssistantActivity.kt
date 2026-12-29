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
import com.shenava.offlineasr.MainActivity
import com.shenava.offlineasr.R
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
    private var query: String? = null
    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) startVoice() else report("بدون دسترسی میکروفون می‌توانی درخواستت را بنویسی.")
    }
    private val audio = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) query?.let(player::play) else report("دسترسی به فایل‌های موسیقی داده نشد.")
        query = null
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
        openList(state?.getString("list") ?: intent.getStringExtra("list"))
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
    override fun onResume() { super.onResume(); panel.show() }
    override fun onStop() {
        if (recording) cancel()
        super.onStop()
    }
    override fun onDestroy() {
        recorder.close()
        player.close()
        super.onDestroy()
    }

    private fun startVoice() {
        player.beforeRecording()
        recording = true
        ui.command.isEnabled = false
        ui.run.isEnabled = false
        ui.mic.setText(R.string.assist_stop_command)
        report("گوش می‌دهم… بعد از صحبت، پایان گفتار را بزن.")
        recorder.start()
    }
    private fun resetVoice() {
        recording = false
        ui.command.isEnabled = true
        ui.run.isEnabled = true
        ui.mic.isEnabled = true
        ui.mic.setText(R.string.assist_speech)
    }
    private fun cancel() {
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
        if (recording) return
        val text = ui.command.text.toString().trim()
        if (text.isEmpty()) return
        val plan = engine.parse(text, prefix)
        prefix = ""
        ui.command.text.clear()
        report(text)
        when (plan) {
            is Plan.Ask -> { prefix = plan.prefix; report(plan.question) }
            is Plan.Timer -> confirm("تایمر ${plan.seconds / 60} دقیقه و ${plan.seconds % 60} ثانیه؟") { clock.timer(plan.seconds) }
            is Plan.Alarm -> confirm("زنگ یک‌باره برای ${plan.at.display()}؟") { clock.alarm(plan.at) }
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
        }
    }

    private fun settings() {
        val prefs = getSharedPreferences("access", MODE_PRIVATE)
        val active = prefs.getBoolean("follow", false)
        val choices = arrayOf("زنگ‌های داخلی دستیار", "انتخاب دستیار پیش‌فرض",
            if (active) "توقف بررسی اعلان واتساپ" else "بررسی اعلان واتساپ", "دسترسی اعلان‌ها در اندروید")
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
            }
        }.show()
    }
    private fun open(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { report("این تنظیم در دستگاه در دسترس نیست.") }
    }
}
