package com.shenava.offlineasr.telegram

import java.util.Locale

/** Pure validation/formatting helpers shared by the UI, the session and unit tests. */
object TelegramRules {
    const val MAX_FILE_BYTES = 2_000_000_000L

    private val usernameRegex = Regex("[A-Za-z0-9_]+")
    private val linkRegex = Regex("""^(?:https?://)?(?:www\.)?t\.me/([^/?#]+).*$""", RegexOption.IGNORE_CASE)
    private val forbiddenNameChars = Regex("""[\\/:*?"<>|]""")
    private val controlChars = Regex("[\\p{Cntrl}]")

    private fun latinDigits(text: String): String = buildString(text.length) {
        for (ch in text) {
            when (ch) {
                in '\u06F0'..'\u06F9' -> append(('0' + (ch - '\u06F0')))
                in '\u0660'..'\u0669' -> append(('0' + (ch - '\u0660')))
                else -> append(ch)
            }
        }
    }

    fun normalizeUsername(raw: String): String? {
        var s = raw.trim()
        linkRegex.matchEntire(s)?.let { s = it.groupValues[1] }
        s = s.removePrefix("@").trim()
        if (s.length !in 3..32 || !usernameRegex.matches(s)) return null
        return s
    }

    fun normalizePhone(raw: String): String? {
        var s = latinDigits(raw).trim()
            .replace(" ", "").replace("-", "").replace("(", "").replace(")", "").replace(".", "")
        if (s.startsWith("00")) s = "+" + s.substring(2)
        else if (!s.startsWith("+")) s = "+$s"
        val digits = s.substring(1)
        if (s.length != digits.length + 1) return null
        if (digits.length !in 8..15 || !digits.all { it in '0'..'9' }) return null
        return "+$digits"
    }

    fun normalizeCode(raw: String): String? {
        val s = latinDigits(raw).trim().replace(" ", "").replace("-", "")
        if (s.length !in 3..10 || !s.all { it in '0'..'9' }) return null
        return s
    }

    fun normalizeApiId(raw: String): Int? {
        val s = latinDigits(raw).trim()
        if (s.isEmpty() || !s.all { it in '0'..'9' }) return null
        val value = s.toIntOrNull() ?: return null
        return value.takeIf { it > 0 }
    }

    fun normalizeApiHash(raw: String): String? {
        val s = raw.trim()
        if (s.length !in 16..128 || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return s
    }

    fun sanitizeFileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = controlChars.replace(base, "").replace(forbiddenNameChars, "_").trim().trim('.')
        val safe = cleaned.ifBlank { "file" }
        if (safe.length <= 120) return safe
        val ext = safe.substringAfterLast('.', "").takeIf { it.length in 1..16 } ?: ""
        val suffix = if (ext.isNotEmpty()) ".$ext" else ""
        val keep = (120 - suffix.length).coerceAtLeast(1)
        return safe.take(keep) + suffix
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0) return "0 بایت"
        if (bytes < 1024) return "$bytes بایت"
        val kb = bytes / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1f کیلوبایت", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1f مگابایت", mb)
        return String.format(Locale.US, "%.2f گیگابایت", mb / 1024.0)
    }

    /**
     * The single place that decides whether a resolved Telegram target is a private chat with
     * one accessible human account other than the logged-in sender.
     */
    fun isHumanPrivateRecipient(
        chatIsPrivate: Boolean,
        chatId: Long,
        chatUserId: Long,
        recipientUserId: Long,
        senderUserId: Long,
        userIsRegular: Boolean,
        userHasAccess: Boolean,
        userIsSupport: Boolean,
        canSendOk: Boolean,
    ): Boolean {
        if (!chatIsPrivate || chatId <= 0L || chatUserId <= 0L || recipientUserId <= 0L || senderUserId <= 0L) return false
        if (chatUserId != recipientUserId) return false
        if (recipientUserId == senderUserId) return false
        if (!userIsRegular || !userHasAccess || userIsSupport) return false
        return canSendOk
    }

    fun friendlyTelegramError(code: Int, message: String?): String {
        val text = message.orEmpty()
        return when {
            text.contains("PHONE_NUMBER_INVALID") -> "شماره تلفن نامعتبر است؛ با کد کشور وارد کنید (مثلاً +98...)."
            text.contains("PHONE_CODE_INVALID") -> "کد تأیید نادرست است."
            text.contains("PHONE_CODE_EXPIRED") -> "کد تأیید منقضی شده است؛ دوباره کد بگیرید."
            text.contains("PASSWORD_HASH_INVALID") -> "رمز دومرحله‌ای نادرست است."
            text.contains("SESSION_PASSWORD_NEEDED") -> "رمز دومرحله‌ای لازم است."
            text.contains("API_ID_INVALID") || text.contains("API_ID_PUBLISHED_FLOOD") ->
                "api_id یا api_hash نامعتبر است؛ آن‌ها را از my.telegram.org دوباره بررسی کنید."
            text.contains("FLOOD_WAIT") || code == 420 -> "محدودیت موقت تلگرام؛ کمی بعد دوباره تلاش کنید."
            code == 401 -> "دسترسی تلگرام رد شد؛ ورود را دوباره انجام دهید."
            code == 406 -> "این درخواست توسط تلگرام پذیرفته نشد."
            text.contains("USERNAME_NOT_OCCUPIED") || text.contains("USERNAME_INVALID") ->
                "کاربری با این نام کاربری پیدا نشد."
            text.contains("CHAT_NOT_FOUND") -> "چت گیرنده پیدا نشد."
            text.contains("USER_DEACTIVATED") || text.contains("USER_IS_BLOCKED") ->
                "حساب گیرنده در دسترس نیست."
            text.isNotBlank() -> "خطای تلگرام ($code): $text"
            else -> "خطای تلگرام ($code)."
        }
    }
}
