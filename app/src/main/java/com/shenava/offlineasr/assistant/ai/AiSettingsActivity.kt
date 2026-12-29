package com.shenava.offlineasr.assistant.ai

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.shenava.offlineasr.BuildConfig
import com.shenava.offlineasr.R
import com.shenava.offlineasr.assistant.ClockParser
import com.shenava.offlineasr.assistant.Plan
import com.shenava.offlineasr.assistant.display
import com.shenava.offlineasr.databinding.ActivityAiSettingsBinding
import java.time.LocalDateTime
import java.util.concurrent.Executors

/** Model status, import/remove, enable switch and a real on-device model test. */
class AiSettingsActivity : AppCompatActivity() {
    private lateinit var ui: ActivityAiSettingsBinding
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "dastur-model-admin") }
    private var importing = false
    private var testing = false
    private lateinit var store: ModelStore

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importModel(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityAiSettingsBinding.inflate(layoutInflater)
        setContentView(ui.root)
        LlmHost.init(applicationContext)
        store = LlmHost.store() ?: ModelStore(applicationContext)

        ui.aiEnabled.isChecked = AiPrefs.enabled(this)
        ui.aiEnabled.setOnCheckedChangeListener { _, checked ->
            if (!importing && !testing) {
                AiPrefs.setEnabled(this, checked)
                refresh()
            }
        }
        ui.aiTest.setOnClickListener { runTest() }
        ui.aiImport.text = "دانلود یا انتخاب فایل مدل"
        ui.aiImport.setOnClickListener {
            com.shenava.offlineasr.PackDownload.choose(this, true, { picker.launch(arrayOf("*/*")) }) {
                ui.aiEnabled.isChecked = true
                refresh()
            }
        }
        ui.aiRemove.setOnClickListener {
            AlertDialog.Builder(this).setMessage(R.string.ai_remove_question)
                .setNegativeButton("لغو", null)
                .setPositiveButton(R.string.ai_remove) { _, _ -> removeModel() }
                .show()
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onStop() {
        if (testing) LlmHost.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdown()
    }

    private fun refresh() {
        ui.aiStatus.text = store.describe()
        ui.aiInfo.text = buildString {
            append(getString(R.string.ai_engine)).append('\n')
            append("موتور بومی: ").append(if (LlmHost.supported()) "در دسترس" else "در دسترس نیست").append('\n')
            append("حافظه آزاد: ").append(store.freeBytes() / (1024 * 1024)).append(" مگابایت\n")
            append(getString(R.string.ai_folder_note))
        }
        val canUse = !importing && !testing
        // AI builds carry the model in the APK; other builds import it once.
        ui.aiImport.isVisible = !BuildConfig.BUNDLED_AI
        ui.aiImport.isEnabled = canUse
        ui.aiRemove.isVisible = store.installed()
        ui.aiRemove.isEnabled = canUse
        ui.aiTest.isEnabled = canUse
        ui.aiEnabled.isEnabled = canUse
        if (!AiPrefs.enabled(this) && ui.aiTestResult.text.isNullOrEmpty()) {
            ui.aiTestResult.text = getString(R.string.ai_off)
        }
    }

    private fun importModel(uri: android.net.Uri) {
        importing = true
        ui.aiTestResult.text = ""
        ui.aiTest.setText(R.string.ai_import)
        refresh()
        worker.execute {
            val result = runCatching { store.import(uri) { percent -> main.post { ui.aiStatus.text = "کپی و بررسی مدل: $percent٪" } } }
            main.post {
                importing = false
                val message = result.exceptionOrNull()?.message ?: getString(R.string.ai_import_done)
                ui.aiTestResult.text = if (result.isSuccess) message else getString(R.string.ai_import_failed, message)
                refresh()
            }
        }
    }

    private fun removeModel() {
        importing = true
        refresh()
        // Free the loaded copy first, then delete the verified file off the UI thread.
        LlmHost.release {
            worker.execute {
                runCatching { store.remove() }
                main.post {
                    importing = false
                    ui.aiTestResult.text = getString(R.string.ai_removed)
                    refresh()
                }
            }
        }
    }

    private fun runTest() {
        if (testing || importing) return
        testing = true
        val sample = "فردا ساعت هفت صبح یادم بنداز دارو بخورم"
        ui.aiTestResult.text = getString(R.string.ai_testing)
        refresh()
        val started = SystemClock.elapsedRealtime()
        LlmHost.analyze(
            request = sample,
            now = LocalDateTime.now(),
            timeoutMs = 60_000L,
            onPhase = { phase -> if (!isDestroyed) ui.aiTestResult.text = phase },
            onDone = { outcome -> main.post { if (!isDestroyed) showTest(sample, outcome, SystemClock.elapsedRealtime() - started) } },
        )
    }

    private fun showTest(sample: String, outcome: AnalyzeOutcome, totalMs: Long) {
        testing = false
        val seconds = String.format(java.util.Locale.US, "%.2f ثانیه", totalMs / 1000.0)
        val source = getString(R.string.ai_source, seconds)
        val body = when (outcome) {
            is AnalyzeOutcome.Parsed -> "جمله: $sample\nخروجی مدل: ${outcome.raw}\nنتیجه: ${summary(outcome.plan)}"
            is AnalyzeOutcome.Unrecognized -> "جمله: $sample\nخروجی مدل: ${outcome.raw}\nخروجی قابل تفسیر نبود."
            is AnalyzeOutcome.Failed -> "تحلیل انجام نشد: ${outcome.reason}"
            AnalyzeOutcome.Cancelled -> getString(R.string.ai_cancelled)
        }
        ui.aiTestResult.text = buildString {
            append(body).append('\n').append(source).append('\n').append(getString(R.string.ai_engine))
        }
        refresh()
    }

    private fun summary(plan: Plan): String = when (plan) {
        is Plan.Alarm -> "زنگ یک‌باره ${plan.at.display()}"
        is Plan.Timer -> "تایمر ${plan.seconds} ثانیه"
        is Plan.Music -> "پخش «${plan.query}»"
        Plan.Control.PAUSE -> "مکث"
        Plan.Control.RESUME -> "ادامه پخش"
        Plan.Control.NEXT -> "آهنگ بعدی"
        Plan.Control.CANCEL -> "لغو"
        is Plan.Add -> "افزودن به ${plan.list.title}: ${plan.items.joinToString("، ")}" +
            (plan.due?.let { " • ${it.display()}" } ?: "")
        is Plan.Show -> "نمایش ${plan.list.title}"
        is Plan.Contact -> "ثبت ${plan.name} با ${plan.number}"
        is Plan.Draft -> "پیام ${if (plan.whatsapp) "واتساپ" else "پیامک"} به ${plan.name}: ${plan.body}"
        is Plan.Ask -> "پرسش: ${plan.question}"
        is Plan.Quantity -> "تغییر «${plan.item}» به ${plan.quantity}"
        is Plan.Remove -> "حذف «${plan.item}» از ${plan.list.title}"
        is Plan.OnArrival -> "یادآوری ورود به «${plan.place}» برای نمایش لیست خرید"
        is Plan.Weekly -> "زنگ هفتگی ${plan.days.joinToString("، ") { ClockParser.dayName(it) }} ساعت ${"%02d:%02d".format(plan.hour, plan.minute)}"
    }
}
