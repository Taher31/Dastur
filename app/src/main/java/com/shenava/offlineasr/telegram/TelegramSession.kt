package com.shenava.offlineasr.telegram

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.shenava.offlineasr.BuildConfig
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * In-process owner of the single TDLib client. All state changes and listener callbacks happen
 * on the Android main thread; TDLib thread callbacks are posted there. Secrets are only read from
 * TelegramSecureStore and are never logged.
 */
object TelegramSession {
    interface Listener {
        fun onStatus(status: TelegramStatus)
        fun onContactsLoaded(contacts: List<ContactInfo>?, error: String?) {}
        fun onRecipientResolved(recipient: RecipientInfo?, error: String?) {}
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<Listener>()
    private var appContext: Context? = null
    private var client: Client? = null
    private var clientToken: Any? = null
    private var opening = false
    private var closing = false
    private var startAfterClose = false
    private var authState: TdApi.AuthorizationState? = null
    private var parametersSent = false
    private var fetchingMe = false
    private var logoutRequested = false
    private var logoutCallback: ((String?) -> Unit)? = null
    private var ownUser: SenderInfo? = null
    @Volatile private var publishedStatus: TelegramStatus? = null
    private val pendingSends = mutableListOf<PendingSend>()
    private val bufferedUpdates = LinkedHashMap<Pair<Long, Long>, BufferedSend>()

    private data class PendingSend(
        val chatId: Long,
        var tempMessageId: Long?,
        val callback: (SendResult) -> Unit,
    )

    private data class BufferedSend(val atMs: Long, val result: SendResult)

    fun currentStatus(): TelegramStatus? = publishedStatus

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            val latch = CountDownLatch(1)
            main.post {
                try {
                    block()
                } finally {
                    latch.countDown()
                }
            }
            latch.await()
        }
    }

    private fun emitStatus(status: TelegramStatus) {
        publishedStatus = status
        for (listener in listeners.toList()) {
            runCatching { listener.onStatus(status) }
        }
    }

    private fun emitContacts(contacts: List<ContactInfo>?, error: String?) {
        for (listener in listeners.toList()) {
            runCatching { listener.onContactsLoaded(contacts, error) }
        }
    }

    private fun emitRecipient(recipient: RecipientInfo?, error: String?) {
        for (listener in listeners.toList()) {
            runCatching { listener.onRecipientResolved(recipient, error) }
        }
    }

    fun register(context: Context, listener: Listener) = onMain {
        val app = context.applicationContext
        appContext = app
        listeners.add(listener)
        if (client == null && !opening && !closing) {
            val creds = runCatching { TelegramSecureStore(app).credentials() }.getOrNull()
            if (creds == null) {
                val current = publishedStatus
                if (current == null || current.stage == TelegramStage.READY || current.stage == TelegramStage.STARTING) {
                    publishedStatus = TelegramStatus(TelegramStage.NO_CREDENTIALS)
                }
            } else {
                val current = publishedStatus
                if (current == null || current.stage == TelegramStage.NO_CREDENTIALS ||
                    current.stage == TelegramStage.LOGGED_OUT || current.stage == TelegramStage.READY
                ) {
                    publishedStatus = TelegramStatus(TelegramStage.STARTING)
                }
            }
        }
        publishedStatus?.let { status -> runCatching { listener.onStatus(status) } }
        if (client == null && !opening && !closing) startClientIfNeeded()
    }

    fun unregister(listener: Listener) = onMain {
        listeners.remove(listener)
        if (listeners.isEmpty()) {
            val c = client
            if (c != null && !closing && !logoutRequested) {
                closing = true
                val token = clientToken
                publishedStatus = null
                c.send(TdApi.Close()) { res ->
                    main.post {
                        if (token != null && token == clientToken && res is TdApi.Error && closing) {
                            closing = false
                            handleClosed(token)
                        }
                    }
                }
            }
        }
    }

    private fun startClientIfNeeded() {
        if (client != null || opening || closing) {
            if (closing) startAfterClose = true
            return
        }
        val ctx = appContext ?: return
        if (listeners.isEmpty()) return
        opening = true
        val creds = runCatching { TelegramSecureStore(ctx).credentials() }.getOrNull()
        if (creds == null) {
            opening = false
            emitStatus(TelegramStatus(TelegramStage.NO_CREDENTIALS))
            return
        }
        val token = Any()
        val newClient = try {
            Client.create(
                Client.ResultHandler { obj -> main.post { processUpdate(token, obj) } },
                Client.ExceptionHandler { },
                Client.ExceptionHandler { },
            )
        } catch (_: Throwable) {
            opening = false
            emitStatus(TelegramStatus(TelegramStage.ERROR, message = "راه‌اندازی موتور تلگرام ممکن نشد."))
            return
        }
        opening = false
        client = newClient
        clientToken = token
        parametersSent = false
        fetchingMe = false
        authState = null
        ownUser = null
        closing = false
        logoutRequested = false
        startAfterClose = false
        emitStatus(TelegramStatus(TelegramStage.STARTING))
        newClient.send(TdApi.GetAuthorizationState()) { obj ->
            main.post { processAuthResult(token, obj) }
        }
    }

    fun saveCredentials(apiId: Int, apiHash: String) = onMain {
        val ctx = appContext ?: return@onMain
        if (apiId <= 0 || apiHash.isBlank() || logoutRequested) return@onMain
        try {
            TelegramSecureStore(ctx).saveCredentials(apiId, apiHash)
        } catch (_: Throwable) {
            emitStatus(TelegramStatus(TelegramStage.ERROR, message = "ذخیرهٔ امن اطلاعات ورود ممکن نشد."))
            return@onMain
        }
        restartClientWithStoredCredentials()
    }

    fun restartWithStoredCredentials() = onMain {
        val ctx = appContext ?: return@onMain
        val creds = runCatching { TelegramSecureStore(ctx).credentials() }.getOrNull()
        if (creds == null) {
            emitStatus(TelegramStatus(TelegramStage.NO_CREDENTIALS))
            return@onMain
        }
        restartClientWithStoredCredentials()
    }

    private fun restartClientWithStoredCredentials() {
        if (logoutRequested) return
        val c = client
        if (c != null) {
            if (closing) {
                startAfterClose = true
                return
            }
            val token = clientToken
            closing = true
            startAfterClose = true
            emitStatus(TelegramStatus(TelegramStage.STARTING, message = "در حال اعمال اطلاعات ورود…"))
            c.send(TdApi.Close()) { res ->
                main.post {
                    if (token != null && token == clientToken && res is TdApi.Error && closing) {
                        closing = false
                        handleClosed(token)
                    }
                }
            }
        } else {
            startClientIfNeeded()
        }
    }

    fun submitPhone(raw: String) = onMain {
        if (publishedStatus?.stage != TelegramStage.WAIT_PHONE) return@onMain
        val phone = TelegramRules.normalizePhone(raw)
        if (phone == null) {
            emitStatus(TelegramStatus(TelegramStage.WAIT_PHONE, message = "شماره تلفن نامعتبر است؛ با کد کشور وارد کنید (مثلاً +98912…)."))
            return@onMain
        }
        val c = client ?: return@onMain
        val token = clientToken ?: return@onMain
        emitStatus(TelegramStatus(TelegramStage.STARTING, message = "در حال ارسال کد تأیید…"))
        c.send(TdApi.SetAuthenticationPhoneNumber(phone, null)) { res ->
            main.post {
                if (token != clientToken) return@post
                if (res is TdApi.Error) {
                    emitStatus(TelegramStatus(TelegramStage.WAIT_PHONE, message = friendly(res)))
                }
            }
        }
    }

    fun submitCode(raw: String) = onMain {
        if (publishedStatus?.stage != TelegramStage.WAIT_CODE) return@onMain
        val code = TelegramRules.normalizeCode(raw)
        if (code == null) {
            emitStatus(TelegramStatus(TelegramStage.WAIT_CODE, message = "کد تأیید را کامل و فقط با رقم وارد کنید."))
            return@onMain
        }
        val c = client ?: return@onMain
        val token = clientToken ?: return@onMain
        emitStatus(TelegramStatus(TelegramStage.STARTING, message = "در حال بررسی کد تأیید…"))
        c.send(TdApi.CheckAuthenticationCode(code)) { res ->
            main.post {
                if (token != clientToken) return@post
                if (res is TdApi.Error) {
                    emitStatus(TelegramStatus(TelegramStage.WAIT_CODE, message = friendly(res)))
                }
            }
        }
    }

    fun submitPassword(password: String) = onMain {
        val current = publishedStatus
        if (current?.stage != TelegramStage.WAIT_PASSWORD) return@onMain
        if (password.isEmpty()) {
            emitStatus(current.copy(message = "رمز دومرحله‌ای را وارد کنید."))
            return@onMain
        }
        val c = client ?: return@onMain
        val token = clientToken ?: return@onMain
        emitStatus(TelegramStatus(TelegramStage.STARTING, message = "در حال بررسی رمز دومرحله‌ای…"))
        c.send(TdApi.CheckAuthenticationPassword(password)) { res ->
            main.post {
                if (token != clientToken) return@post
                if (res is TdApi.Error) {
                    emitStatus(TelegramStatus(
                        TelegramStage.WAIT_PASSWORD,
                        message = friendly(res),
                        passwordHint = current.passwordHint,
                    ))
                }
            }
        }
    }

    fun logout(callback: (String?) -> Unit) = onMain {
        val ctx = appContext
        val c = client
        val token = clientToken
        if (c == null || token == null) {
            if (ctx != null) clearLocalAfterLogout(ctx)
            emitStatus(TelegramStatus(TelegramStage.LOGGED_OUT))
            callback(null)
            return@onMain
        }
        if (logoutRequested || closing) {
            callback("عملیات ورود/خروج در حال انجام است؛ کمی بعد دوباره تلاش کنید.")
            return@onMain
        }
        logoutRequested = true
        logoutCallback = callback
        if (authState is TdApi.AuthorizationStateReady) {
            c.send(TdApi.LogOut()) { res ->
                main.post {
                    if (token != clientToken) {
                        logoutRequested = false
                        val cb = logoutCallback
                        logoutCallback = null
                        cb?.invoke("ارتباط با تلگرام قطع شد.")
                        return@post
                    }
                    if (res is TdApi.Error) {
                        logoutRequested = false
                        val cb = logoutCallback
                        logoutCallback = null
                        cb?.invoke(friendly(res))
                    }
                }
            }
        } else {
            // Not fully authorized yet: closing and clearing local data is the safe cancellation.
            closing = true
            c.send(TdApi.Close()) { res ->
                main.post {
                    if (token == clientToken && res is TdApi.Error && closing) {
                        closing = false
                        logoutRequested = false
                        val cb = logoutCallback
                        logoutCallback = null
                        cb?.invoke("بستن نشست تلگرام ممکن نشد.")
                    }
                }
            }
        }
    }

    private fun clearLocalAfterLogout(ctx: Context) {
        runCatching { TelegramSecureStore(ctx).clearAll() }
        deleteTdlibData(ctx)
        val copiedFile = DailyStore.get(ctx).filePath
        DailyAlarms.disable(ctx)
        if (copiedFile.isNotBlank()) DailyFileStore.deleteCopied(ctx, copiedFile)
        DailyStore.update(ctx) { cfg ->
            cfg.copy(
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
                scheduleToken = null,
                pendingOccurrenceMs = null,
                pendingOccurrenceKey = null,
                lastClaimedKey = null,
                lastAttemptAtMs = 0L,
                lastOutcome = "",
                lastOutcomeDetail = "",
                lastSuccessAtMs = 0L,
            )
        }
    }

    private fun deleteTdlibData(ctx: Context) {
        runCatching { File(ctx.noBackupFilesDir, "tdlib").deleteRecursively() }
    }

    private fun processAuthResult(token: Any, obj: TdApi.Object) {
        if (token != clientToken) return
        when (obj) {
            is TdApi.AuthorizationState -> processAuthState(token, obj)
            is TdApi.Error -> emitStatus(TelegramStatus(TelegramStage.ERROR, message = friendly(obj)))
        }
    }

    private fun processUpdate(token: Any, obj: TdApi.Object) {
        if (token != clientToken) return
        try {
            when (obj) {
                is TdApi.UpdateAuthorizationState -> processAuthState(token, obj.authorizationState)
                is TdApi.UpdateMessageSendSucceeded -> onSendSucceeded(token, obj)
                is TdApi.UpdateMessageSendFailed -> onSendFailed(token, obj)
                is TdApi.UpdateDeleteMessages -> onDeleteMessages(token, obj)
            }
        } catch (_: Throwable) {
            // Never crash TDLib's dispatch path or log message contents.
        }
    }

    private fun processAuthState(token: Any, state: TdApi.AuthorizationState) {
        if (token != clientToken) return
        val c = client ?: return
        authState = state
        when (state) {
            is TdApi.AuthorizationStateWaitTdlibParameters -> {
                if (parametersSent) return
                val ctx = appContext ?: return
                val store = TelegramSecureStore(ctx)
                val creds = runCatching { store.credentials() }.getOrNull()
                if (creds == null) {
                    emitStatus(TelegramStatus(TelegramStage.NO_CREDENTIALS))
                    return
                }
                val key = try {
                    store.databaseKey()
                } catch (e: Exception) {
                    emitStatus(TelegramStatus(TelegramStage.ERROR, message = e.message ?: "کلید پایگاه داده تلگرام در دسترس نیست."))
                    return
                }
                val base = File(ctx.noBackupFilesDir, "tdlib")
                val dbDir = File(base, "database")
                val filesDir = File(base, "files")
                if ((!dbDir.exists() && !dbDir.mkdirs()) || (!filesDir.exists() && !filesDir.mkdirs())) {
                    emitStatus(TelegramStatus(TelegramStage.ERROR, message = "ساخت پوشهٔ دادهٔ تلگرام ممکن نشد."))
                    return
                }
                parametersSent = true
                val query = TdApi.SetTdlibParameters(
                    false,
                    dbDir.absolutePath,
                    filesDir.absolutePath,
                    key,
                    true,
                    true,
                    false,
                    false,
                    creds.apiId,
                    creds.apiHash,
                    "fa",
                    Build.MODEL.takeIf { !it.isNullOrBlank() } ?: "Android",
                    Build.VERSION.RELEASE ?: "",
                    BuildConfig.VERSION_NAME,
                )
                c.send(query) { res ->
                    main.post {
                        if (token != clientToken) return@post
                        if (res is TdApi.Error) {
                            parametersSent = false
                            emitStatus(TelegramStatus(TelegramStage.ERROR, message = friendly(res)))
                        }
                    }
                }
            }
            is TdApi.AuthorizationStateWaitPhoneNumber ->
                emitStatus(TelegramStatus(TelegramStage.WAIT_PHONE))
            is TdApi.AuthorizationStateWaitCode ->
                emitStatus(TelegramStatus(TelegramStage.WAIT_CODE))
            is TdApi.AuthorizationStateWaitPassword ->
                emitStatus(TelegramStatus(
                    TelegramStage.WAIT_PASSWORD,
                    passwordHint = state.passwordHint?.takeIf { it.isNotBlank() },
                ))
            is TdApi.AuthorizationStateWaitRegistration ->
                emitStatus(TelegramStatus(
                    TelegramStage.WAIT_PHONE,
                    message = "این شماره در تلگرام ثبت نشده است؛ شمارهٔ حساب موجود خود را وارد کنید.",
                ))
            is TdApi.AuthorizationStateWaitEmailAddress,
            is TdApi.AuthorizationStateWaitEmailCode ->
                emitStatus(TelegramStatus(
                    TelegramStage.UNSUPPORTED,
                    message = "حساب شما ورود با ایمیل را درخواست کرده است؛ این برنامه فقط ورود با شماره، کد و رمز دومرحله‌ای را پشتیبانی می‌کند.",
                ))
            is TdApi.AuthorizationStateWaitOtherDeviceConfirmation ->
                emitStatus(TelegramStatus(
                    TelegramStage.UNSUPPORTED,
                    message = "تلگرام تأیید از دستگاه دیگر را می‌خواهد؛ این روش در این برنامه پشتیبانی نمی‌شود.",
                ))
            is TdApi.AuthorizationStateWaitPremiumPurchase ->
                emitStatus(TelegramStatus(
                    TelegramStage.UNSUPPORTED,
                    message = "این وضعیت به خرید پریمیوم نیاز دارد و در این برنامه پشتیبانی نمی‌شود.",
                ))
            is TdApi.AuthorizationStateReady -> {
                if (ownUser != null && publishedStatus?.stage == TelegramStage.READY) return
                if (fetchingMe) return
                fetchingMe = true
                c.send(TdApi.GetMe()) { res ->
                    main.post {
                        if (token != clientToken) return@post
                        fetchingMe = false
                        when (res) {
                            is TdApi.User -> {
                                if (res.id <= 0L || res.type !is TdApi.UserTypeRegular) {
                                    emitStatus(TelegramStatus(TelegramStage.ERROR, message = "حساب تلگرام فعلی یک حساب شخصی معمولی نیست."))
                                } else {
                                    val info = SenderInfo(res.id, userDisplayName(res), userUsername(res))
                                    ownUser = info
                                    emitStatus(TelegramStatus(TelegramStage.READY, ownUser = info))
                                }
                            }
                            is TdApi.Error -> emitStatus(TelegramStatus(TelegramStage.ERROR, message = friendly(res)))
                            else -> emitStatus(TelegramStatus(TelegramStage.ERROR, message = "اطلاعات حساب تلگرام دریافت نشد."))
                        }
                    }
                }
            }
            is TdApi.AuthorizationStateLoggingOut,
            is TdApi.AuthorizationStateClosing ->
                emitStatus(TelegramStatus(TelegramStage.STARTING, message = "در حال خروج از حساب تلگرام…"))
            is TdApi.AuthorizationStateClosed -> handleClosed(token)
            else -> emitStatus(TelegramStatus(TelegramStage.UNSUPPORTED, message = "این وضعیت ورود در برنامه پشتیبانی نمی‌شود."))
        }
    }

    private fun handleClosed(token: Any) {
        if (token != clientToken) return
        val ctx = appContext
        val pending = pendingSends.toList()
        pendingSends.clear()
        bufferedUpdates.clear()
        val didLogout = logoutRequested
        val callback = logoutCallback
        client = null
        clientToken = null
        authState = null
        parametersSent = false
        fetchingMe = false
        closing = false
        opening = false
        ownUser = null
        logoutRequested = false
        logoutCallback = null
        for (p in pending) {
            runCatching { p.callback(SendResult.Uncertain("ارتباط با تلگرام پیش از تأیید ارسال بسته شد.")) }
        }
        if (didLogout) {
            startAfterClose = false
            if (ctx != null) clearLocalAfterLogout(ctx)
            emitStatus(TelegramStatus(TelegramStage.LOGGED_OUT))
            callback?.invoke(null)
        } else if (listeners.isNotEmpty()) {
            val restart = startAfterClose
            startAfterClose = false
            if (restart) startClientIfNeeded() else startClientIfNeeded()
        } else {
            startAfterClose = false
            publishedStatus = null
        }
    }

    fun loadContacts() = onMain {
        val c = client
        val token = clientToken
        if (c == null || token == null || authState !is TdApi.AuthorizationStateReady ||
            publishedStatus?.stage != TelegramStage.READY
        ) {
            emitContacts(null, "ابتدا وارد حساب تلگرام شوید.")
            return@onMain
        }
        c.send(TdApi.GetContacts()) { res ->
            main.post {
                if (token != clientToken) {
                    emitContacts(null, "ارتباط با تلگرام قطع شد.")
                    return@post
                }
                if (res !is TdApi.Users) {
                    emitContacts(null, if (res is TdApi.Error) friendly(res) else "دریافت مخاطبان ناموفق بود.")
                    return@post
                }
                val ids = res.userIds.take(150).toLongArray()
                val ownerId = ownUser?.id ?: 0L
                fetchContactUsers(token, c, ids, 0, mutableListOf(), ownerId) { list ->
                    emitContacts(list.sortedBy { it.displayName }, null)
                }
            }
        }
    }

    private fun fetchContactUsers(
        token: Any,
        c: Client,
        ids: LongArray,
        index: Int,
        found: MutableList<ContactInfo>,
        ownerId: Long,
        done: (List<ContactInfo>) -> Unit,
    ) {
        if (token != clientToken) return
        if (index >= ids.size) {
            done(found.toList())
            return
        }
        c.send(TdApi.GetUser(ids[index])) { res ->
            main.post {
                if (token != clientToken) return@post
                if (res is TdApi.User && res.id > 0L && res.id != ownerId &&
                    res.type is TdApi.UserTypeRegular && res.haveAccess && !res.isSupport
                ) {
                    found.add(ContactInfo(res.id, userDisplayName(res), userUsername(res)))
                }
                fetchContactUsers(token, c, ids, index + 1, found, ownerId, done)
            }
        }
    }

    fun resolveUsername(raw: String) = onMain {
        val username = TelegramRules.normalizeUsername(raw)
        if (username == null) {
            emitRecipient(null, "نام کاربری نامعتبر است؛ مثل @username وارد کنید.")
            return@onMain
        }
        val c = client
        val token = clientToken
        if (c == null || token == null || authState !is TdApi.AuthorizationStateReady ||
            publishedStatus?.stage != TelegramStage.READY
        ) {
            emitRecipient(null, "ابتدا وارد حساب تلگرام شوید.")
            return@onMain
        }
        c.send(TdApi.SearchPublicChat(username)) { res ->
            main.post {
                if (token != clientToken) {
                    emitRecipient(null, "ارتباط با تلگرام قطع شد.")
                    return@post
                }
                if (res is TdApi.Chat) {
                    val userId = (res.type as? TdApi.ChatTypePrivate)?.userId
                    if (userId == null || userId <= 0L) {
                        emitRecipient(null, "این نام کاربری مربوط به گروه یا کانال است؛ فقط چت خصوصی یک انسان پذیرفته می‌شود.")
                        return@post
                    }
                    resolveChatRecipient(token, c, res, userId) { recipient, error ->
                        emitRecipient(recipient, error)
                    }
                } else {
                    val publicError = if (res is TdApi.Error) friendly(res) else "کاربری با این نام کاربری پیدا نشد."
                    searchContactByUsername(token, c, username) { recipient ->
                        if (recipient != null) emitRecipient(recipient, null)
                        else emitRecipient(null, publicError)
                    }
                }
            }
        }
    }

    private fun searchContactByUsername(
        token: Any,
        c: Client,
        username: String,
        done: (RecipientInfo?) -> Unit,
    ) {
        c.send(TdApi.SearchContacts(username, 20)) { res ->
            main.post {
                if (token != clientToken || res !is TdApi.Users) {
                    done(null)
                    return@post
                }
                findContactMatch(token, c, res.userIds.take(20).toLongArray(), 0, username, done)
            }
        }
    }

    private fun findContactMatch(
        token: Any,
        c: Client,
        ids: LongArray,
        index: Int,
        username: String,
        done: (RecipientInfo?) -> Unit,
    ) {
        if (token != clientToken || index >= ids.size) {
            done(null)
            return
        }
        c.send(TdApi.GetUser(ids[index])) { res ->
            main.post {
                if (token != clientToken) {
                    done(null)
                    return@post
                }
                if (res is TdApi.User) {
                    val usernames = res.usernames
                    val matches = usernames?.activeUsernames?.any { it.equals(username, ignoreCase = true) } == true ||
                        usernames?.editableUsername?.equals(username, ignoreCase = true) == true
                    if (matches && res.id > 0L && res.id != (ownUser?.id ?: 0L)) {
                        c.send(TdApi.CreatePrivateChat(res.id, false)) { chatRes ->
                            main.post {
                                if (token != clientToken) {
                                    done(null)
                                    return@post
                                }
                                if (chatRes is TdApi.Chat) {
                                    resolveChatRecipient(token, c, chatRes, res.id) { recipient, _ ->
                                        if (recipient != null) done(recipient)
                                        else findContactMatch(token, c, ids, index + 1, username, done)
                                    }
                                } else {
                                    findContactMatch(token, c, ids, index + 1, username, done)
                                }
                            }
                        }
                        return@post
                    }
                }
                findContactMatch(token, c, ids, index + 1, username, done)
            }
        }
    }

    fun resolveContact(userId: Long) = onMain {
        val c = client
        val token = clientToken
        if (c == null || token == null || authState !is TdApi.AuthorizationStateReady ||
            publishedStatus?.stage != TelegramStage.READY
        ) {
            emitRecipient(null, "ابتدا وارد حساب تلگرام شوید.")
            return@onMain
        }
        if (userId <= 0L) {
            emitRecipient(null, "مخاطب نامعتبر است.")
            return@onMain
        }
        if (userId == (ownUser?.id ?: 0L)) {
            emitRecipient(null, "نمی‌توانید فایل را به خودتان بفرستید؛ یک مخاطب دیگر انتخاب کنید.")
            return@onMain
        }
        c.send(TdApi.CreatePrivateChat(userId, false)) { res ->
            main.post {
                if (token != clientToken) {
                    emitRecipient(null, "ارتباط با تلگرام قطع شد.")
                    return@post
                }
                if (res !is TdApi.Chat) {
                    emitRecipient(null, if (res is TdApi.Error) friendly(res) else "چت خصوصی با این مخاطب ساخته نشد.")
                    return@post
                }
                resolveChatRecipient(token, c, res, userId) { recipient, error ->
                    emitRecipient(recipient, error)
                }
            }
        }
    }

    private fun resolveChatRecipient(
        token: Any,
        c: Client,
        chat: TdApi.Chat,
        expectedUserId: Long?,
        onDone: (RecipientInfo?, String?) -> Unit,
    ) {
        val privateType = chat.type as? TdApi.ChatTypePrivate
        if (privateType == null || chat.id <= 0L) {
            onDone(null, "این مقصد چت خصوصی نیست؛ فقط چت خصوصی یک انسان پذیرفته می‌شود.")
            return
        }
        val userId = privateType.userId
        if (userId <= 0L || (expectedUserId != null && expectedUserId != userId)) {
            onDone(null, "مخاطب انتخاب‌شده با چت خصوصی هم‌خوانی ندارد.")
            return
        }
        val ownerId = ownUser?.id ?: 0L
        if (ownerId > 0L && userId == ownerId) {
            onDone(null, "نمی‌توانید فایل را به خودتان بفرستید؛ یک مخاطب دیگر انتخاب کنید.")
            return
        }
        c.send(TdApi.GetUser(userId)) { userRes ->
            main.post {
                if (token != clientToken) {
                    onDone(null, "ارتباط با تلگرام قطع شد.")
                    return@post
                }
                if (userRes !is TdApi.User) {
                    onDone(null, if (userRes is TdApi.Error) friendly(userRes) else "اطلاعات گیرنده دریافت نشد.")
                    return@post
                }
                val user = userRes
                if (user.id != userId || user.id <= 0L || user.type !is TdApi.UserTypeRegular ||
                    !user.haveAccess || user.isSupport
                ) {
                    onDone(null, "فقط حساب انسانی و در دسترس (نه ربات، کانال یا گروه) پذیرفته می‌شود.")
                    return@post
                }
                c.send(TdApi.CanSendMessageToUser(userId, false)) { canRes ->
                    main.post {
                        if (token != clientToken) {
                            onDone(null, "ارتباط با تلگرام قطع شد.")
                            return@post
                        }
                        if (canRes is TdApi.CanSendMessageToUserResultOk) {
                            val valid = TelegramRules.isHumanPrivateRecipient(
                                chatIsPrivate = true,
                                chatId = chat.id,
                                chatUserId = userId,
                                recipientUserId = userId,
                                senderUserId = ownerId,
                                userIsRegular = true,
                                userHasAccess = true,
                                userIsSupport = false,
                                canSendOk = true,
                            )
                            if (!valid) onDone(null, "گیرنده معتبر نیست.")
                            else onDone(RecipientInfo(chat.id, userId, userDisplayName(user), userUsername(user)), null)
                        } else {
                            val message = when (canRes) {
                                is TdApi.CanSendMessageToUserResultUserRestrictsNewChats ->
                                    "گیرنده پیام از افراد ناشناس را محدود کرده است؛ ابتدا در تلگرام با او گفتگو کنید یا مخاطبش شوید."
                                is TdApi.CanSendMessageToUserResultUserHasPaidMessages ->
                                    "گیرنده فقط پیام ستاره‌دار (پرداختی) می‌پذیرد؛ این برنامه بدون پریمیوم/پرداخت ارسال نمی‌کند."
                                is TdApi.CanSendMessageToUserResultUserIsDeleted ->
                                    "حساب گیرنده حذف شده است."
                                is TdApi.Error -> friendly(canRes)
                                else -> "امکان ارسال پیام به این کاربر وجود ندارد."
                            }
                            onDone(null, message)
                        }
                    }
                }
            }
        }
    }

    fun verifySenderAndRecipient(config: DailyConfig, callback: (String?) -> Unit) = onMain {
        val c = client
        val token = clientToken
        if (c == null || token == null || authState !is TdApi.AuthorizationStateReady ||
            publishedStatus?.stage != TelegramStage.READY
        ) {
            callback("حساب تلگرام آماده نیست؛ دوباره وارد شوید.")
            return@onMain
        }
        if (config.senderUserId <= 0L || config.recipientUserId <= 0L || config.recipientChatId <= 0L) {
            callback("تنظیمات فرستنده یا گیرنده کامل نیست.")
            return@onMain
        }
        c.send(TdApi.GetMe()) { meRes ->
            main.post {
                if (token != clientToken) {
                    callback("ارتباط با تلگرام قطع شد.")
                    return@post
                }
                if (meRes !is TdApi.User) {
                    callback(if (meRes is TdApi.Error) friendly(meRes) else "حساب فرستنده بررسی نشد.")
                    return@post
                }
                if (meRes.id != config.senderUserId || meRes.id <= 0L ||
                    meRes.type !is TdApi.UserTypeRegular
                ) {
                    callback("حساب تلگرام فعلی با فرستندهٔ تأییدشده یکسان نیست؛ زمان‌بندی را دوباره تأیید کنید.")
                    return@post
                }
                val senderId = meRes.id
                c.send(TdApi.GetChat(config.recipientChatId)) { chatRes ->
                    main.post {
                        if (token != clientToken) {
                            callback("ارتباط با تلگرام قطع شد.")
                            return@post
                        }
                        if (chatRes !is TdApi.Chat) {
                            callback(if (chatRes is TdApi.Error) friendly(chatRes) else "چت گیرنده پیدا نشد.")
                            return@post
                        }
                        val chat = chatRes
                        val privateType = chat.type as? TdApi.ChatTypePrivate
                        val chatUserId = privateType?.userId ?: 0L
                        if (privateType == null || chat.id != config.recipientChatId ||
                            chatUserId != config.recipientUserId
                        ) {
                            callback("گیرندهٔ تأییدشده دیگر یک چت خصوصی معتبر نیست.")
                            return@post
                        }
                        c.send(TdApi.GetUser(config.recipientUserId)) { userRes ->
                            main.post {
                                if (token != clientToken) {
                                    callback("ارتباط با تلگرام قطع شد.")
                                    return@post
                                }
                                if (userRes !is TdApi.User) {
                                    callback(if (userRes is TdApi.Error) friendly(userRes) else "اطلاعات گیرنده دریافت نشد.")
                                    return@post
                                }
                                val user = userRes
                                if (user.id != config.recipientUserId || user.id <= 0L ||
                                    user.type !is TdApi.UserTypeRegular || !user.haveAccess || user.isSupport
                                ) {
                                    callback("گیرنده باید یک حساب انسانی در دسترس باشد (نه ربات، کانال یا گروه).")
                                    return@post
                                }
                                c.send(TdApi.CanSendMessageToUser(config.recipientUserId, false)) { canRes ->
                                    main.post {
                                        if (token != clientToken) {
                                            callback("ارتباط با تلگرام قطع شد.")
                                            return@post
                                        }
                                        val valid = canRes is TdApi.CanSendMessageToUserResultOk &&
                                            TelegramRules.isHumanPrivateRecipient(
                                                chatIsPrivate = true,
                                                chatId = chat.id,
                                                chatUserId = chatUserId,
                                                recipientUserId = config.recipientUserId,
                                                senderUserId = senderId,
                                                userIsRegular = true,
                                                userHasAccess = true,
                                                userIsSupport = false,
                                                canSendOk = true,
                                            )
                                        if (valid) callback(null) else {
                                            val message = when (canRes) {
                                                is TdApi.CanSendMessageToUserResultUserRestrictsNewChats ->
                                                    "گیرنده پیام از افراد ناشناس را محدود کرده است."
                                                is TdApi.CanSendMessageToUserResultUserHasPaidMessages ->
                                                    "گیرنده فقط پیام پرداختی می‌پذیرد."
                                                is TdApi.CanSendMessageToUserResultUserIsDeleted ->
                                                    "حساب گیرنده حذف شده است."
                                                is TdApi.Error -> friendly(canRes)
                                                else -> "امکان ارسال به گیرندهٔ تأییدشده وجود ندارد."
                                            }
                                            callback(message)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun sendDocument(chatId: Long, filePath: String, callback: (SendResult) -> Unit) = onMain {
        val c = client
        val token = clientToken
        if (c == null || token == null || authState !is TdApi.AuthorizationStateReady ||
            publishedStatus?.stage != TelegramStage.READY
        ) {
            callback(SendResult.Failed("حساب تلگرام آماده نیست."))
            return@onMain
        }
        if (chatId <= 0L || filePath.isBlank()) {
            callback(SendResult.Failed("چت یا فایل نامعتبر است."))
            return@onMain
        }
        val pending = PendingSend(chatId, null, callback)
        pendingSends.add(pending)
        val content = TdApi.InputMessageDocument(
            TdApi.InputDocument(TdApi.InputFileLocal(filePath), null, false),
            null,
        )
        val query = TdApi.SendMessage(chatId, null, null, null, null, content)
        c.send(query) { res -> main.post { processSendResult(token, pending, res) } }
    }

    private fun processSendResult(token: Any, pending: PendingSend, res: TdApi.Object) {
        if (token != clientToken) {
            completeSend(pending, SendResult.Uncertain("ارتباط با تلگرام قطع شد."))
            return
        }
        if (pending !in pendingSends) return
        when (res) {
            is TdApi.Message -> {
                if (res.chatId != pending.chatId) {
                    completeSend(pending, SendResult.Failed("چت پاسخ تلگرام با گیرنده هم‌خوانی ندارد."))
                    return
                }
                when (val state = res.sendingState) {
                    null -> completeSend(pending, SendResult.Succeeded(res.id))
                    is TdApi.MessageSendingStateFailed -> {
                        val error = state.error
                        completeSend(
                            pending,
                            SendResult.Failed(
                                if (error != null) friendly(error) else "ارسال ناموفق بود.",
                            ),
                        )
                    }
                    else -> {
                        pending.tempMessageId = res.id
                        val buffered = bufferedUpdates.remove(res.chatId to res.id)
                        if (buffered != null) completeSend(pending, buffered.result)
                    }
                }
            }
            is TdApi.Error -> completeSend(pending, SendResult.Failed(friendly(res)))
            else -> completeSend(pending, SendResult.Uncertain("پاسخ نامشخص از تلگرام دریافت شد."))
        }
    }

    private fun onSendSucceeded(token: Any, update: TdApi.UpdateMessageSendSucceeded) {
        if (token != clientToken) return
        val chatId = update.message.chatId
        val oldId = update.oldMessageId
        val pending = pendingSends.firstOrNull { it.chatId == chatId && it.tempMessageId == oldId }
        if (pending != null) {
            completeSend(pending, SendResult.Succeeded(update.message.id))
        } else {
            bufferSendUpdate(chatId, oldId, SendResult.Succeeded(update.message.id))
        }
    }

    private fun onSendFailed(token: Any, update: TdApi.UpdateMessageSendFailed) {
        if (token != clientToken) return
        val chatId = update.message.chatId
        val oldId = update.oldMessageId
        val result = SendResult.Failed(friendly(update.error))
        val pending = pendingSends.firstOrNull { it.chatId == chatId && it.tempMessageId == oldId }
        if (pending != null) {
            completeSend(pending, result)
        } else {
            bufferSendUpdate(chatId, oldId, result)
        }
    }

    private fun onDeleteMessages(token: Any, update: TdApi.UpdateDeleteMessages) {
        if (token != clientToken) return
        val ids = update.messageIds.toSet()
        val matches = pendingSends.filter { it.chatId == update.chatId && it.tempMessageId in ids }
        for (pending in matches) {
            completeSend(pending, SendResult.Failed("پیام پیش از تأیید ارسال حذف شد."))
        }
    }

    private fun bufferSendUpdate(chatId: Long, oldId: Long, result: SendResult) {
        val now = System.currentTimeMillis()
        bufferedUpdates.entries.removeAll { now - it.value.atMs > 60_000L }
        while (bufferedUpdates.size >= 64) {
            val first = bufferedUpdates.keys.firstOrNull() ?: break
            bufferedUpdates.remove(first)
        }
        bufferedUpdates[chatId to oldId] = BufferedSend(now, result)
    }

    private fun completeSend(pending: PendingSend, result: SendResult) {
        if (pendingSends.remove(pending)) {
            runCatching { pending.callback(result) }
        }
    }

    private fun friendly(error: TdApi.Error): String =
        TelegramRules.friendlyTelegramError(error.code, error.message)

    private fun userUsername(user: TdApi.User): String? =
        user.usernames?.activeUsernames?.firstOrNull { it.isNotBlank() }
            ?: user.usernames?.editableUsername?.takeIf { it.isNotBlank() }

    private fun userDisplayName(user: TdApi.User): String {
        val full = listOf(user.firstName.orEmpty(), user.lastName.orEmpty())
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (full.isNotBlank()) return full
        val username = userUsername(user)
        return if (username != null) "@$username" else "کاربر تلگرام"
    }
}
