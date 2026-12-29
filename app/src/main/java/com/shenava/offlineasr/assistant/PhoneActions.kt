package com.shenava.offlineasr.assistant

import android.app.Notification
import android.app.PendingIntent
import androidx.core.app.NotificationCompat
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.service.quicksettings.TileService
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.time.LocalDateTime

class AssistantTile : TileService() {
    // The PendingIntent overload does not exist before API 34.
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    override fun onClick() {
        unlockAndRun {
            val launch = Intent(this, AssistantActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(
                PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_IMMUTABLE)
            ) else startActivityAndCollapse(launch)
        }
    }
}

private const val WHATSAPP = "com.whatsapp"
private fun mobile(raw: String): String? {
    val digits = latinDigits(raw).filter(Char::isDigit)
    return when {
        digits.matches(Regex("09[0-9]{9}")) -> "98" + digits.drop(1)
        digits.matches(Regex("989[0-9]{9}")) -> digits
        raw.startsWith("+") && digits.length in 8..15 -> digits
        else -> null
    }
}

/** A matching notification is evidence of an incoming message only. Never read its text. */
class ReplyListener : NotificationListenerService() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (Build.VERSION.SDK_INT < 28 || sbn.packageName != WHATSAPP ||
            !getSharedPreferences("access", MODE_PRIVATE).getBoolean("follow", false)) return
        val note = sbn.notification
        if (note.category != Notification.CATEGORY_MESSAGE ||
            note.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val style = runCatching { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(note) }
            .getOrNull() ?: return
        if (style.isGroupConversation || style.conversationTitle != null) return
        val message = style.messages.lastOrNull() ?: return
        val sender = message.person?.uri?.takeIf { it.startsWith("tel:") } ?: return
        val phone = mobile(Uri.parse(sender).schemeSpecificPart) ?: return
        val time = message.timestamp
        if (time <= 0 || time > System.currentTimeMillis()) return
        worker.launch { Organizer.get(applicationContext).observe(phone, time) }
    }
    override fun onDestroy() {
        worker.cancel()
        super.onDestroy()
    }
}

/** Android's contact picker grants temporary access to one phone number. */
class PhoneActions(
    private val host: AppCompatActivity,
    private val report: (String) -> Unit,
    private val follow: (Plan.Add, String?) -> Unit
) {
    private var draft: Plan.Draft? = null
    private var sent: Pair<String, String?>? = null
    private val conversation = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val (name, phone) = sent ?: return@registerForActivityResult
        sent = null
        AlertDialog.Builder(host).setTitle("پیام را فرستادی؟")
            .setMessage("اگر فرستادی، برای فردا همین ساعت پیگیری «$name» را ثبت کنم؟")
            .setNegativeButton("نه", null).setPositiveButton("فرستادم، پیگیری کن") { _, _ ->
                follow(Plan.Add(ListKind.WAITING, listOf(name), LocalDateTime.now().plusDays(1).withSecond(0).withNano(0)), phone)
            }.show()
    }

    private val picker = host.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val plan = draft ?: return@registerForActivityResult
        draft = null
        val uri = result.data?.data ?: return@registerForActivityResult report("انتخاب مخاطب لغو شد.")
        host.lifecycleScope.launch {
            val picked = withContext(Dispatchers.IO) {
                val cols = arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER)
                runCatching {
                    host.contentResolver.query(uri, cols, null, null, null)?.use {
                        if (it.moveToFirst()) (it.getString(0) ?: plan.name) to it.getString(1) else null
                    }
                }.getOrNull()
            } ?: return@launch report("شماره مخاطب در دسترس نیست.")
            val number = mobile(picked.second.orEmpty()) ?: return@launch report("شماره موبایل را با پیش‌شماره کشور انتخاب کن.")
            val name = picked.first
            val wa = plan.whatsapp
            val channel = if (wa) "واتساپ" else "پیامک"
            AlertDialog.Builder(host).setTitle("$channel برای $name")
                .setMessage("مخاطب درخواستی: ${plan.name}\n+$number\n\n${plan.body}")
                .setNegativeButton("لغو", null).setPositiveButton("باز کردن پیش‌نویس") { _, _ ->
                    val intent = if (wa) Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://wa.me/$number").buildUpon().appendQueryParameter("text", plan.body).build())
                        .setPackage(WHATSAPP)
                    else Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", "+$number", null))
                        .putExtra("sms_body", plan.body)
                    sent = name to if (wa) number else null
                    runCatching { conversation.launch(intent) }.onFailure {
                        sent = null
                        report("برنامه مقصد در دسترس نیست.")
                    }
                }.show()
        }
    }

    fun compose(plan: Plan.Draft) {
        draft = plan
        report("شماره ${plan.name} را انتخاب کن.")
        runCatching { picker.launch(Intent(Intent.ACTION_PICK).setType(ContactsContract.CommonDataKinds.Phone.CONTENT_TYPE)) }
            .onFailure { draft = null; report("انتخاب مخاطب ممکن نشد.") }
    }

    fun insert(contact: Plan.Contact) {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)
            .putExtra(ContactsContract.Intents.Insert.NAME, contact.name)
            .putExtra(ContactsContract.Intents.Insert.PHONE, contact.number)
        runCatching { host.startActivity(intent) }.onFailure { report("دفترچه تلفن در دسترس نیست.") }
    }
}
