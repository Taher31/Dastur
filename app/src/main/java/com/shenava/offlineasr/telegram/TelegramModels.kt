package com.shenava.offlineasr.telegram

data class SenderInfo(
    val id: Long,
    val displayName: String,
    val username: String? = null,
)

data class RecipientInfo(
    val chatId: Long,
    val userId: Long,
    val displayName: String,
    val username: String? = null,
)

data class ContactInfo(
    val userId: Long,
    val displayName: String,
    val username: String? = null,
)

data class CopiedFile(
    val path: String,
    val name: String,
    val size: Long,
    val sha256: String,
)

/** Non-secret daily-send configuration. Secrets live encrypted in TelegramSecureStore. */
data class DailyConfig(
    val enabled: Boolean = false,
    val hour: Int = 9,
    val minute: Int = 0,
    val scheduleToken: String? = null,
    val senderUserId: Long = 0L,
    val senderName: String = "",
    val senderUsername: String? = null,
    val recipientChatId: Long = 0L,
    val recipientUserId: Long = 0L,
    val recipientName: String = "",
    val recipientUsername: String? = null,
    val filePath: String = "",
    val fileName: String = "",
    val fileSize: Long = 0L,
    val fileSha256: String = "",
    val pendingOccurrenceMs: Long? = null,
    val pendingOccurrenceKey: String? = null,
    val lastClaimedKey: String? = null,
    val lastAttemptAtMs: Long = 0L,
    val lastOutcome: String = "",
    val lastOutcomeDetail: String = "",
    val lastSuccessAtMs: Long = 0L,
)

object DailyOutcome {
    const val SENDING = "SENDING"
    const val SUCCESS = "SUCCESS"
    const val FAILED = "FAILED"
    const val UNCERTAIN = "UNCERTAIN"
}

sealed class SendResult {
    data class Succeeded(val messageId: Long) : SendResult()
    data class Failed(val reason: String) : SendResult()
    data class Uncertain(val reason: String) : SendResult()
}

enum class TelegramStage {
    NO_CREDENTIALS,
    STARTING,
    WAIT_PHONE,
    WAIT_CODE,
    WAIT_PASSWORD,
    READY,
    UNSUPPORTED,
    ERROR,
    LOGGED_OUT,
}

data class TelegramStatus(
    val stage: TelegramStage,
    val message: String? = null,
    val ownUser: SenderInfo? = null,
    val passwordHint: String? = null,
)
