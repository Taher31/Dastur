package com.shenava.offlineasr.telegram

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.shenava.offlineasr.R
import com.shenava.offlineasr.databinding.ActivityTelegramBinding
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/** In-app Telegram personal-account login and daily fixed-file send configuration. */
class TelegramActivity : AppCompatActivity(), TelegramSession.Listener {
    private lateinit var ui: ActivityTelegramBinding
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "dastur-telegram-file") }
    private lateinit var secure: TelegramSecureStore

    private var status: TelegramStatus = TelegramStatus(TelegramStage.STARTING)
    private var lastStage: TelegramStage? = null
    private var active = false
    private var hasStoredApi = false
    private var apiPanelOpen = false
    private var accountMessage: String? = null

    private var draftRecipient: RecipientInfo? = null
    private var draftFile: CopiedFile? = null
    private var draftHour = 9
    private var draftMinute = 0

    private var copying = false
    private var awaitingRecipient = false
    private var contactsLoading = false
    private var recipientMessage: String? = null
    private var verifying = false
    private var pendingEnableAfterPermission = false

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) copyFile(uri)
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && pendingEnableAfterPermission) {
            pendingEnableAfterPermission = false
            onEnableClicked()
        } else if (!granted) {
            pendingEnableAfterPermission = false
            actionMessage(getString(R.string.tg_notification_note))
            refreshAll()
        }
    }

    private val sessionListener = object : TelegramSession.Listener {
        override fun onStatus(newStatus: TelegramStatus) = this@TelegramActivity.onStatus(newStatus)

        override fun onContactsLoaded(contacts: List<ContactInfo>?, error: String?) =
            this@TelegramActivity.onContactsLoaded(contacts, error)

        override fun onRecipientResolved(recipient: RecipientInfo?, error: String?) =
            this@TelegramActivity.onRecipientResolved(recipient, error)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityTelegramBinding.inflate(layoutInflater)
        setContentView(ui.root)
        secure = TelegramSecureStore(applicationContext)

        val config = DailyStore.get(this)
        draftHour = config.hour
        draftMinute = config.minute
        if (config.recipientChatId > 0L && config.recipientUserId > 0L) {
            draftRecipient = RecipientInfo(
                chatId = config.recipientChatId,
                userId = config.recipientUserId,
                displayName = config.recipientName.ifBlank { "کاربر تلگرام" },
                username = config.recipientUsername,
            )
        }
        draftFile = config.filePath.takeIf { it.isNotBlank() }?.let { path ->
            val f = File(path)
            if (f.isFile && f.length() > 0L) {
                CopiedFile(path, config.fileName.ifBlank { f.name }, f.length(), config.fileSha256)
            } else null
        }
        val storedId = runCatching { secure.apiIdForDisplay() }.getOrNull()
        hasStoredApi = storedId != null
        apiPanelOpen = storedId == null
        if (storedId != null) ui.apiId.setText(storedId.toString())

        ui.toggleApi.setOnClickListener {
            apiPanelOpen = !apiPanelOpen
            accountMessage = null
            refreshAll()
        }
        ui.saveApi.setOnClickListener { saveApiCredentials() }
        ui.requestCode.setOnClickListener {
            accountMessage = null
            ui.codeInput.setText("")
            ui.passwordInput.setText("")
            TelegramSession.submitPhone(ui.phoneInput.text.toString())
            refreshAll()
        }
        ui.verifyCode.setOnClickListener {
            accountMessage = null
            val code = ui.codeInput.text.toString()
            TelegramSession.submitCode(code)
            ui.codeInput.setText("")
            refreshAll()
        }
        ui.verifyPassword.setOnClickListener {
            accountMessage = null
            val password = ui.passwordInput.text.toString()
            TelegramSession.submitPassword(password)
            ui.passwordInput.setText("")
            refreshAll()
        }
        ui.logout.setOnClickListener { confirmLogout() }

        ui.resolveUsername.setOnClickListener {
            recipientMessage = null
            awaitingRecipient = true
            refreshAll()
            TelegramSession.resolveUsername(ui.recipientUsername.text.toString())
        }
        ui.loadContacts.setOnClickListener {
            recipientMessage = null
            contactsLoading = true
            refreshAll()
            TelegramSession.loadContacts()
        }

        ui.pickFile.setOnClickListener {
            if (!copying && !verifying) {
                recipientMessage = null
                runCatching { filePicker.launch(arrayOf("*/*")) }
                    .onFailure { actionMessage("انتخاب فایل ممکن نشد: ${it.message ?: "خطای ناشناخته"}") }
            }
        }
        ui.pickTime.setOnClickListener {
            if (verifying) return@setOnClickListener
            TimePickerDialog(
                this,
                { _, hour, minute ->
                    draftHour = hour.coerceIn(0, 23)
                    draftMinute = minute.coerceIn(0, 59)
                    refreshAll()
                },
                draftHour,
                draftMinute,
                true,
            ).show()
        }
        ui.exactPermission.setOnClickListener { openExactAlarmSettings() }
        ui.enableDaily.setOnClickListener { onEnableClicked() }
        ui.disableDaily.setOnClickListener { confirmDisable() }

        refreshAll()
    }

    override fun onStart() {
        super.onStart()
        active = true
        TelegramSession.register(applicationContext, sessionListener)
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        runCatching { DailyAlarms.ensureScheduledIfMissing(applicationContext) }
        refreshAll()
    }

    override fun onStop() {
        active = false
        verifying = false
        pendingEnableAfterPermission = false
        TelegramSession.unregister(sessionListener)
        super.onStop()
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    override fun onStatus(newStatus: TelegramStatus) {
        val previousStage = lastStage
        status = newStatus
        if (newStatus.stage != previousStage) {
            lastStage = newStatus.stage
            accountMessage = null
            apiPanelOpen = newStatus.stage == TelegramStage.NO_CREDENTIALS ||
                newStatus.stage == TelegramStage.LOGGED_OUT ||
                newStatus.stage == TelegramStage.ERROR
            if (newStatus.stage == TelegramStage.LOGGED_OUT ||
                newStatus.stage == TelegramStage.NO_CREDENTIALS
            ) {
                hasStoredApi = false
            } else if (newStatus.stage == TelegramStage.WAIT_PHONE ||
                newStatus.stage == TelegramStage.WAIT_CODE ||
                newStatus.stage == TelegramStage.WAIT_PASSWORD ||
                newStatus.stage == TelegramStage.READY
            ) {
                hasStoredApi = true
            }
            if (newStatus.stage == TelegramStage.LOGGED_OUT) {
                draftRecipient = null
                draftFile = null
                recipientMessage = null
                awaitingRecipient = false
                contactsLoading = false
                ui.apiId.setText("")
                ui.recipientUsername.setText("")
            }
        }
        if (!active) return
        refreshAll()
    }

    override fun onRecipientResolved(recipient: RecipientInfo?, error: String?) {
        awaitingRecipient = false
        if (recipient != null) {
            draftRecipient = recipient
            recipientMessage = null
            ui.recipientUsername.setText("")
        } else {
            recipientMessage = error ?: "گیرنده انتخاب نشد."
        }
        if (active) refreshAll()
    }

    override fun onContactsLoaded(contacts: List<ContactInfo>?, error: String?) {
        contactsLoading = false
        if (contacts == null) {
            recipientMessage = error ?: "دریافت مخاطبان ناموفق بود."
            if (active) refreshAll()
            return
        }
        if (contacts.isEmpty()) {
            recipientMessage = getString(R.string.tg_contacts_empty)
            if (active) refreshAll()
            return
        }
        if (!active) return
        refreshAll()
        val labels = contacts.map { c ->
            c.displayName + (c.username?.let { " (@$it)" } ?: "") + " — ${c.userId}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.tg_recipient_title)
            .setItems(labels) { _, index ->
                val picked = contacts[index]
                recipientMessage = null
                awaitingRecipient = true
                refreshAll()
                TelegramSession.resolveContact(picked.userId)
            }
            .setNegativeButton(R.string.tg_cancel, null)
            .show()
    }

    private fun saveApiCredentials() {
        val apiId = TelegramRules.normalizeApiId(ui.apiId.text.toString())
        val apiHash = TelegramRules.normalizeApiHash(ui.apiHash.text.toString())
        if (apiId == null) {
            accountMessage = "api_id نامعتبر است؛ عدد مثبت ثبت‌شده در my.telegram.org را وارد کنید."
            refreshAll()
            return
        }
        if (apiHash == null) {
            accountMessage = "api_hash نامعتبر است؛ رشتهٔ هگز ۳۲ کاراکتری my.telegram.org را وارد کنید."
            refreshAll()
            return
        }
        accountMessage = null
        hasStoredApi = true
        apiPanelOpen = false
        ui.apiHash.setText("")
        TelegramSession.saveCredentials(apiId, apiHash)
        refreshAll()
    }

    private fun confirmLogout() {
        AlertDialog.Builder(this)
            .setTitle(R.string.tg_logout)
            .setMessage("از حساب تلگرام خارج می‌شوید؛ اطلاعات ورود، زمان‌بندی ارسال روزانه و فایل کپی‌شده از این برنامه پاک می‌شود. ادامه می‌دهید؟")
            .setNegativeButton(R.string.tg_cancel, null)
            .setPositiveButton(R.string.tg_ok) { _, _ ->
                verifying = false
                accountMessage = null
                actionMessage("در حال خروج از حساب تلگرام…")
                TelegramSession.logout { error ->
                    if (!active) return@logout
                    verifying = false
                    if (error != null) {
                        actionMessage("خروج ممکن نشد: $error")
                    } else {
                        draftRecipient = null
                        draftFile = null
                        recipientMessage = null
                        awaitingRecipient = false
                        contactsLoading = false
                        copying = false
                        ui.apiId.setText("")
                        ui.apiHash.setText("")
                        ui.phoneInput.setText("")
                        ui.codeInput.setText("")
                        ui.passwordInput.setText("")
                        ui.recipientUsername.setText("")
                        hasStoredApi = false
                        apiPanelOpen = true
                        actionMessage("از حساب تلگرام خارج شدید؛ زمان‌بندی و فایل کپی‌شده حذف شد.")
                    }
                    refreshAll()
                }
                refreshAll()
            }
            .show()
    }

    private fun copyFile(uri: Uri) {
        if (copying || verifying) return
        copying = true
        actionMessage("در حال کپی فایل به حافظهٔ خصوصی برنامه…")
        refreshAll()
        val app = applicationContext
        worker.execute {
            val result = runCatching { DailyFileStore.copyFromUri(app, uri) }
            main.post {
                copying = false
                val copied = result.getOrNull()
                if (copied != null) {
                    val oldPath = draftFile?.path
                    val current = DailyStore.get(app)
                    // Keep a file that is still referenced by an active schedule until re-confirmed.
                    if (!oldPath.isNullOrBlank() && oldPath != copied.path && oldPath != current.filePath) {
                        DailyFileStore.deleteCopied(app, oldPath)
                    }
                    if (isFinishing || isDestroyed) {
                        if (copied.path != current.filePath) DailyFileStore.deleteCopied(app, copied.path)
                        return@post
                    }
                    draftFile = copied
                    actionMessage("فایل در حافظهٔ خصوصی برنامه کپی شد.")
                } else if (!isFinishing && !isDestroyed) {
                    actionMessage("کپی فایل ممکن نشد: ${result.exceptionOrNull()?.message ?: "خطای ناشناخته"}")
                }
                if (active) refreshAll()
            }
        }
    }

    private fun onEnableClicked() {
        if (verifying) return
        if (copying) {
            actionMessage("کپی فایل هنوز کامل نشده است؛ کمی صبر کنید.")
            refreshAll()
            return
        }
        if (awaitingRecipient || contactsLoading) {
            actionMessage("بررسی گیرنده هنوز کامل نشده است؛ کمی صبر کنید.")
            refreshAll()
            return
        }
        val sender = status.ownUser
        if (status.stage != TelegramStage.READY || sender == null) {
            actionMessage("برای فعال‌سازی ابتدا وارد حساب شخصی تلگرام شوید.")
            refreshAll()
            return
        }
        val recipient = draftRecipient
        if (recipient == null) {
            actionMessage("ابتدا گیرنده را با نام کاربری یا از مخاطبان انتخاب کنید.")
            refreshAll()
            return
        }
        val file = draftFile
        if (file == null || !File(file.path).isFile || File(file.path).length() != file.size) {
            actionMessage("ابتدا فایل ثابت روزانه را انتخاب کنید.")
            refreshAll()
            return
        }
        if (!DailyAlarms.canScheduleExact(this)) {
            actionMessage("برای ارسال سر وقت، اجازهٔ «آلارم و یادآوری دقیق» لازم است؛ آن را فعال کنید و دوباره تأیید بزنید.")
            openExactAlarmSettings()
            refreshAll()
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingEnableAfterPermission = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tg_confirm_title)
            .setMessage(confirmationText(sender, recipient, file))
            .setNegativeButton(R.string.tg_cancel, null)
            .setPositiveButton(R.string.tg_ok) { _, _ -> verifyAndCommit(sender, recipient, file) }
            .show()
    }

    private fun verifyAndCommit(sender: SenderInfo, recipient: RecipientInfo, file: CopiedFile) {
        val app = applicationContext
        val current = DailyStore.get(app)
        val snapshot = current.copy(
            senderUserId = sender.id,
            senderName = sender.displayName,
            senderUsername = sender.username,
            recipientChatId = recipient.chatId,
            recipientUserId = recipient.userId,
            recipientName = recipient.displayName,
            recipientUsername = recipient.username,
            filePath = file.path,
            fileName = file.name,
            fileSize = file.size,
            fileSha256 = file.sha256,
        )
        verifying = true
        actionMessage("در حال بررسی نهایی فرستنده و گیرنده با تلگرام…")
        refreshAll()
        TelegramSession.verifySenderAndRecipient(snapshot) { error ->
            if (!active) return@verifySenderAndRecipient
            if (error != null) {
                verifying = false
                actionMessage("تأیید ممکن نشد: $error")
                refreshAll()
                return@verifySenderAndRecipient
            }
            commitConfig(sender, recipient, file)
        }
    }

    private fun commitConfig(sender: SenderInfo, recipient: RecipientInfo, file: CopiedFile) {
        val app = applicationContext
        val previous = DailyStore.get(app)
        val token = UUID.randomUUID().toString()
        val outcome = DailyAlarms.configure(
            app,
            { old ->
                old.copy(
                    enabled = true,
                    hour = draftHour,
                    minute = draftMinute,
                    scheduleToken = token,
                    senderUserId = sender.id,
                    senderName = sender.displayName,
                    senderUsername = sender.username,
                    recipientChatId = recipient.chatId,
                    recipientUserId = recipient.userId,
                    recipientName = recipient.displayName,
                    recipientUsername = recipient.username,
                    filePath = file.path,
                    fileName = file.name,
                    fileSize = file.size,
                    fileSha256 = file.sha256,
                    pendingOccurrenceMs = null,
                    pendingOccurrenceKey = null,
                    lastOutcome = "",
                    lastOutcomeDetail = "",
                    lastAttemptAtMs = 0L,
                    lastSuccessAtMs = 0L,
                )
            },
            ZonedDateTime.now(),
        )
        if (previous.filePath.isNotBlank() && previous.filePath != file.path) {
            DailyFileStore.deleteCopied(app, previous.filePath)
        }
        verifying = false
        actionMessage(
            when (outcome) {
                is DailyAlarms.ScheduleOutcome.Scheduled ->
                    "ارسال روزانه فعال شد.\n" +
                        "ارسال بعدی: ${formatEpoch(outcome.at.toInstant().toEpochMilli())}\n" +
                        "فایل: ${file.name}\n" +
                        "گیرنده: ${recipient.displayName}"
                DailyAlarms.ScheduleOutcome.NoExactPermission ->
                    "تنظیمات ذخیره شد، اما اجازهٔ آلارم دقیق داده نشده است؛ دکمهٔ «اجازهٔ آلارم دقیق» را بزنید تا زمان‌بندی فعال شود."
                DailyAlarms.ScheduleOutcome.Disabled ->
                    "ارسال روزانه غیرفعال است."
                is DailyAlarms.ScheduleOutcome.Failed ->
                    "تنظیمات ذخیره شد اما زمان‌بندی آلارم ممکن نشد: ${outcome.reason}"
            },
        )
        refreshAll()
    }

    private fun confirmDisable() {
        if (verifying || copying) return
        AlertDialog.Builder(this)
            .setTitle(R.string.tg_disable_title)
            .setMessage("ارسال روزانه متوقف می‌شود، آلارم بعدی لغو می‌شود و فایل کپی‌شده در حافظهٔ خصوصی برنامه حذف می‌شود. ادامه می‌دهید؟")
            .setNegativeButton(R.string.tg_cancel, null)
            .setPositiveButton(R.string.tg_disable) { _, _ -> disableDaily() }
            .show()
    }

    private fun disableDaily() {
        val app = applicationContext
        val previous = DailyStore.get(app)
        DailyAlarms.disable(app)
        val paths = buildSet {
            if (previous.filePath.isNotBlank()) add(previous.filePath)
            draftFile?.path?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        paths.forEach { DailyFileStore.deleteCopied(app, it) }
        DailyStore.update(app) { cfg ->
            cfg.copy(
                enabled = false,
                scheduleToken = null,
                senderUserId = 0L,
                senderName = "",
                senderUsername = null,
                recipientChatId = 0L,
                recipientUserId = 0L,
                recipientName = "",
                recipientUsername = null,
                filePath = "",
                fileName = "",
                fileSize = 0L,
                fileSha256 = "",
                pendingOccurrenceMs = null,
                pendingOccurrenceKey = null,
                lastOutcome = "",
                lastOutcomeDetail = "",
                lastAttemptAtMs = 0L,
                lastSuccessAtMs = 0L,
            )
        }
        draftRecipient = null
        draftFile = null
        recipientMessage = null
        awaitingRecipient = false
        contactsLoading = false
        ui.recipientUsername.setText("")
        actionMessage("ارسال روزانه متوقف شد و فایل کپی‌شده حذف شد.")
        refreshAll()
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < 31) return
        val packageUri = Uri.parse("package:$packageName")
        val opened = runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, packageUri))
        }.isSuccess
        if (!opened) {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)) }
        }
    }

    private fun refreshAll() {
        updateAccountUi()
        updateRecipientUi()
        updateFileUi()
        updateTimeUi()
        updateSummaryUi()
        updateButtonsAndPermissions()
    }

    private fun updateAccountUi() {
        val stage = status.stage
        val base = when (stage) {
            TelegramStage.NO_CREDENTIALS -> "برای شروع، api_id و api_hash خود را وارد کنید."
            TelegramStage.STARTING -> status.message ?: "در حال اتصال به تلگرام…"
            TelegramStage.WAIT_PHONE -> status.message ?: "شماره تلفن حساب تلگرام خود را با کد کشور وارد کنید."
            TelegramStage.WAIT_CODE -> status.message ?: "کد تأیید ارسال‌شده به تلگرام را وارد کنید."
            TelegramStage.WAIT_PASSWORD -> status.message ?: "رمز دومرحله‌ای حساب تلگرام را وارد کنید."
            TelegramStage.READY -> status.ownUser?.let { user ->
                val username = user.username?.let { " (@$it)" } ?: ""
                "وارد شدید: ${user.displayName}$username\nشناسهٔ کاربری تلگرام: ${user.id}"
            } ?: "وارد حساب تلگرام شدید."
            TelegramStage.UNSUPPORTED -> status.message ?: "این وضعیت حساب تلگرام پشتیبانی نمی‌شود."
            TelegramStage.ERROR -> status.message ?: "خطای تلگرام."
            TelegramStage.LOGGED_OUT -> "از حساب خارج شدید. برای فعال‌سازی دوباره وارد شوید."
        }
        ui.accountStatus.text = if (accountMessage.isNullOrBlank()) base else "$base\n$accountMessage"

        val showApiPanel = apiPanelOpen || stage == TelegramStage.NO_CREDENTIALS || stage == TelegramStage.LOGGED_OUT
        ui.apiSection.isVisible = showApiPanel
        ui.toggleApi.isVisible = hasStoredApi &&
            stage != TelegramStage.NO_CREDENTIALS &&
            stage != TelegramStage.LOGGED_OUT
        ui.toggleApi.text = if (showApiPanel) "بستن ویرایش api_id و api_hash" else getString(R.string.tg_toggle_api)
        ui.phoneSection.isVisible = stage == TelegramStage.WAIT_PHONE
        ui.codeSection.isVisible = stage == TelegramStage.WAIT_CODE
        ui.passwordSection.isVisible = stage == TelegramStage.WAIT_PASSWORD
        if (stage == TelegramStage.WAIT_PASSWORD) {
            val hint = status.passwordHint
            ui.passwordHint.text = if (hint.isNullOrBlank()) {
                "رمز دومرحله‌ای حساب تلگرام را وارد کنید."
            } else {
                "راهنمای رمز: $hint"
            }
            ui.passwordHint.isVisible = true
        } else {
            ui.passwordHint.isVisible = false
        }
        ui.logout.isVisible = stage == TelegramStage.READY ||
            stage == TelegramStage.WAIT_PHONE ||
            stage == TelegramStage.WAIT_CODE ||
            stage == TelegramStage.WAIT_PASSWORD ||
            stage == TelegramStage.UNSUPPORTED ||
            stage == TelegramStage.ERROR
        ui.logout.isEnabled = !verifying && !copying
    }

    private fun updateRecipientUi() {
        val text = when {
            awaitingRecipient -> "در حال بررسی گیرنده با تلگرام…"
            contactsLoading -> "در حال دریافت مخاطبان تلگرام…"
            else -> {
                val selected = draftRecipient?.let { r ->
                    val username = r.username?.let { " (@$it)" } ?: ""
                    "گیرندهٔ انتخاب‌شده: ${r.displayName}$username\nشناسهٔ کاربر: ${r.userId} • شناسهٔ چت خصوصی: ${r.chatId}"
                }
                val message = recipientMessage
                when {
                    selected != null && message != null -> "$selected\n$message"
                    selected != null -> selected
                    message != null -> message
                    status.stage != TelegramStage.READY ->
                        "برای انتخاب گیرنده ابتدا وارد حساب تلگرام شوید."
                    else -> "هنوز گیرنده‌ای انتخاب نشده است."
                }
            }
        }
        ui.recipientStatus.text = text
    }

    private fun updateFileUi() {
        val f = draftFile
        ui.fileStatus.text = when {
            copying -> "در حال کپی فایل به حافظهٔ خصوصی برنامه…"
            f != null -> buildString {
                append(f.name).append('\n')
                append("حجم: ").append(TelegramRules.formatBytes(f.size)).append('\n')
                append("SHA-256: ").append(f.sha256.take(24)).append("…\n")
                append("این فایل یک‌بار در حافظهٔ خصوصی برنامه کپی شده و ارسال روزانه از همین کپی انجام می‌شود.")
            }
            else -> "فایلی انتخاب نشده است. فایل انتخابی یک‌بار کپی می‌شود و دیگر به دسترسی به فایل اصلی نیاز نیست."
        }
    }

    private fun updateTimeUi() {
        val zone = ZoneId.systemDefault()
        ui.timeStatus.text = String.format(
            Locale.US,
            "ساعت ارسال روزانه: %02d:%02d به وقت محلی (%s)",
            draftHour,
            draftMinute,
            zone.id,
        )
    }

    private fun updateSummaryUi() {
        val config = DailyStore.get(this)
        val sb = StringBuilder()
        sb.append(if (config.enabled) "وضعیت: فعال" else "وضعیت: غیرفعال").append('\n')

        val sender = status.ownUser
        sb.append("فرستنده: ").append(
            if (sender != null) {
                val username = sender.username?.let { " (@$it)" } ?: ""
                "${sender.displayName}$username — شناسهٔ کاربر: ${sender.id}"
            } else if (config.senderUserId > 0L) {
                val username = config.senderUsername?.let { " (@$it)" } ?: ""
                "${config.senderName}$username — شناسهٔ کاربر: ${config.senderUserId}"
            } else {
                "وارد نشده"
            },
        ).append('\n')

        val recipient = draftRecipient
        sb.append("گیرنده: ").append(
            if (recipient != null) {
                val username = recipient.username?.let { " (@$it)" } ?: ""
                "${recipient.displayName}$username — شناسهٔ کاربر: ${recipient.userId}، شناسهٔ چت: ${recipient.chatId}"
            } else if (config.recipientUserId > 0L) {
                val username = config.recipientUsername?.let { " (@$it)" } ?: ""
                "${config.recipientName}$username — شناسهٔ کاربر: ${config.recipientUserId}، شناسهٔ چت: ${config.recipientChatId}"
            } else {
                "انتخاب نشده"
            },
        ).append('\n')

        val file = draftFile
        sb.append("فایل: ").append(
            if (file != null) "${file.name} (${TelegramRules.formatBytes(file.size)})"
            else if (config.filePath.isNotBlank()) config.fileName
            else "انتخاب نشده",
        ).append('\n')

        sb.append(
            String.format(
                Locale.US,
                "ساعت روزانه: %02d:%02d به وقت محلی",
                draftHour,
                draftMinute,
            ),
        ).append('\n')

        if (config.enabled) {
            val pending = config.pendingOccurrenceMs
            sb.append("ارسال بعدی: ").append(
                if (pending != null) formatEpoch(pending) else "زمان‌بندی نشده (اجازهٔ آلارم دقیق داده نشده است)",
            ).append('\n')
        }

        if (config.lastOutcome.isNotBlank()) {
            val label = when (config.lastOutcome) {
                DailyOutcome.SUCCESS -> "موفق"
                DailyOutcome.FAILED -> "ناموفق (ارسالی انجام نشد)"
                DailyOutcome.UNCERTAIN -> "نامشخص (بدون تلاش تکراری خودکار)"
                DailyOutcome.SENDING -> "در حال ارسال"
                else -> config.lastOutcome
            }
            sb.append("آخرین نتیجه: ").append(label)
            if (config.lastOutcomeDetail.isNotBlank()) sb.append(" — ").append(config.lastOutcomeDetail)
            sb.append('\n')
            if (config.lastAttemptAtMs > 0L) {
                sb.append("زمان آخرین تلاش: ").append(formatEpoch(config.lastAttemptAtMs)).append('\n')
            }
        }
        if (config.lastSuccessAtMs > 0L) {
            sb.append("آخرین ارسال موفق: ").append(formatEpoch(config.lastSuccessAtMs)).append('\n')
        }
        ui.scheduleSummary.text = sb.toString().trimEnd()
    }

    private fun updateButtonsAndPermissions() {
        val exactOk = DailyAlarms.canScheduleExact(this)
        val notificationsOk = Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        val config = DailyStore.get(this)
        val ready = status.stage == TelegramStage.READY && status.ownUser != null
        val waiting = awaitingRecipient || contactsLoading

        ui.resolveUsername.isEnabled = ready && !waiting && !verifying && !copying
        ui.loadContacts.isEnabled = ready && !waiting && !verifying && !copying
        ui.pickFile.isEnabled = !copying && !verifying
        ui.pickTime.isEnabled = !copying && !verifying
        ui.enableDaily.isEnabled = !copying && !verifying && !waiting
        ui.disableDaily.isEnabled = !copying && !verifying &&
            (config.enabled || draftRecipient != null || draftFile != null || draftFile?.path != config.filePath)
        ui.toggleApi.isEnabled = !verifying && !copying
        ui.saveApi.isEnabled = !verifying && !copying
        ui.requestCode.isEnabled = !verifying && !copying
        ui.verifyCode.isEnabled = !verifying && !copying
        ui.verifyPassword.isEnabled = !verifying && !copying
        ui.exactPermission.isVisible = !exactOk
        ui.exactPermission.isEnabled = !verifying && !copying
        ui.notificationNote.isVisible = !notificationsOk
    }

    private fun confirmationText(sender: SenderInfo, recipient: RecipientInfo, file: CopiedFile): String {
        val senderUsername = sender.username?.let { " (@$it)" } ?: ""
        val recipientUsername = recipient.username?.let { " (@$it)" } ?: ""
        return buildString {
            append("فرستنده: ${sender.displayName}$senderUsername — شناسهٔ کاربر: ${sender.id}\n")
            append("گیرنده: ${recipient.displayName}$recipientUsername — شناسهٔ کاربر: ${recipient.userId}، شناسهٔ چت خصوصی: ${recipient.chatId}\n")
            append("فایل: ${file.name} (${TelegramRules.formatBytes(file.size)})\n")
            append("اثر انگشت SHA-256: ${file.sha256.take(24)}…\n")
            append(String.format(Locale.US, "زمان: هر روز ساعت %02d:%02d به وقت محلی\n", draftHour, draftMinute))
            append("\nبا تأیید، این فایل هر روز فقط یک‌بار با حساب تلگرام شما به همین چت خصوصی ارسال می‌شود. اگر نتیجهٔ ارسال نامشخص باشد، برنامه برای جلوگیری از ارسال تکراری خودکار تلاش نمی‌کند.")
        }
    }

    private fun actionMessage(message: String) {
        ui.actionStatus.text = message
    }

    private fun formatEpoch(ms: Long): String {
        val formatter = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm", Locale.US)
        return formatter.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))
    }
}
