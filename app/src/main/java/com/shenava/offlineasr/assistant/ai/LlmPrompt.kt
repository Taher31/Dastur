package com.shenava.offlineasr.assistant.ai

import java.time.LocalDateTime

/**
 * Prompt and output grammar for the local Qwen3-0.6B model.
 *
 * The grammar constrains decoding to one fixed JSON object with a fixed key order, so the model
 * can never produce free text, extra keys, markdown or thinking blocks. Thinking is off
 * (`/no_think` + grammar), the context is short and the answer is at most ~120 tokens.
 */
object LlmPrompt {
    const val MAX_REQUEST_CHARS = 300

    /** GBNF grammar compiled by llama.cpp; keys match [PlanJson]. */
    val GRAMMAR: String = """
        root ::= "{\"kind\":" kind ",\"control\":" control ",\"list\":" list ",\"day\":" day ",\"hour\":" hour ",\"minute\":" minute ",\"seconds\":" seconds ",\"due\":" due ",\"channel\":" channel ",\"name\":" str ",\"number\":" num ",\"body\":" str ",\"query\":" str ",\"items\":" items ",\"question\":" str "}"
        kind ::= "\"alarm\"" | "\"timer\"" | "\"music\"" | "\"control\"" | "\"add\"" | "\"show\"" | "\"contact\"" | "\"draft\"" | "\"clarify\"" | "\"none\""
        control ::= "\"pause\"" | "\"resume\"" | "\"next\"" | "\"cancel\"" | "\"none\""
        list ::= "\"shopping\"" | "\"task\"" | "\"waiting\"" | "\"none\""
        day ::= "\"today\"" | "\"tomorrow\"" | "\"after_tomorrow\"" | "\"saturday\"" | "\"sunday\"" | "\"monday\"" | "\"tuesday\"" | "\"wednesday\"" | "\"thursday\"" | "\"friday\"" | "\"none\""
        due ::= "\"today\"" | "\"tomorrow\"" | "\"friday\"" | "\"next_week\"" | "\"weekend\"" | "\"none\""
        channel ::= "\"whatsapp\"" | "\"sms\"" | "\"none\""
        hour ::= "-1" | [0-9] | [12][0-9]
        minute ::= [0-9] | [0-5][0-9]
        seconds ::= [0-9]{1,5}
        num ::= "\"" "-"? [0-9]{0,15} "\""
        str ::= "\"" chars{0,120} "\""
        chars ::= [a-zA-Z0-9 \u0600-\u06FF\u200c.,!?؛،:()_+/-]
        items ::= "[" (item ("," item){0,9})? "]"
        item ::= "\"" itemchars{1,60} "\""
        itemchars ::= [\u0600-\u06FF\u200c 0-9۰-۹]
    """.trimIndent()

    private fun ex(kind: String, list: String = "none", day: String = "none", hour: Int = -1, minute: Int = 0,
                   seconds: Int = 0, due: String = "none", channel: String = "none", name: String = "",
                   body: String = "", query: String = "", items: String = "", question: String = ""): String =
        """{"kind":"$kind","control":"none","list":"$list","day":"$day","hour":$hour,"minute":$minute,"seconds":$seconds,"due":"$due","channel":"$channel","name":"$name","number":"","body":"$body","query":"$query","items":[$items],"question":"$question"}"""

    val SYSTEM: String = """
        تو «دستور» هستی؛ مفسر فرمان‌های فارسی برای یک دستیار گوشی. درخواست کاربر را به یک شیء JSON تبدیل کن. فقط یک JSON بده.
        کلیدها به همین ترتیب: kind، control، list، day، hour، minute، seconds، due، channel، name، number، body، query، items، question.
        راهنما:
        - kind=alarm: زنگ، آلارم، بیدارم کن، «یادآور/یادم بذار» با ساعت. hour ۲۴ساعته (۴ عصر=16)؛ اگر ساعت نگفته -1. day: today/tomorrow/after_tomorrow/نام روز هفته انگلیسی/none(نزدیک‌ترین بار). ساعت مبهم یا «هر ...» تکرارشونده → clarify.
        - kind=timer: تایمر یا «چند دقیقه دیگه یادآوری کن/خبرم کن»؛ seconds طول به ثانیه.
        - kind=music: فقط وقتی آهنگ خواسته شده؛ query نام آهنگ/خواننده از متن کاربر. مکث/ادامه/بعدی/قطع → control=pause/resume/next/cancel با kind=control.
        - kind=add: خرید: list=shopping و هر قلم با مقدارش در items (اقلام را عیناً فارسی از جمله کاربر بنویس، نه حروف لاتین؛ فقط وقتی فعل خرید مثل «بخر» در جمله است). کار: list=task و due=today/tomorrow/friday/weekend(آخر هفته)/next_week(هفته آینده)/none. پیگیری پیام: list=waiting.
        - kind=show: «چی باید بخرم»، «لیست خرید»، «برنامه‌ام» → list=shopping/task/waiting.
        - kind=contact: ذخیره شماره؛ name و number فقط ارقام 09...؛ شماره ناقص → clarify.
        - kind=draft: پیام؛ name مخاطب، body عین متن پیام، channel=whatsapp/sms؛ کانال نامعلوم → clarify.
        - kind=clarify: فقط وقتی داده اصلی کم است؛ question یک پرسش کوتاه فارسی.
        - kind=none: درخواست بی‌ربط یا کار غیرمجاز (روشن کردن وای‌فای، زنگ زدن به کسی، قیمت دلار، کم کردن صدا، پخش تصادفی).
        - از روی مثال‌ها زمان یا نام نساز؛ هر مقدار را از متن کاربر بردار. خنثی: control/list/day/due/channel="none"، hour=-1، minute=0، seconds=0، رشته‌ها ""، items=[].
        مثال‌ها:
        کاربر: «یه آهنگ آروم از شجریان پخش کن» → ${ex("music", query = "شجریان")}
        کاربر: «به مامان اس ام اس بده که امشب دیر میام» → ${ex("draft", channel = "sms", name = "مامان", body = "امشب دیر میام")}
        کاربر: «فردا ساعت ۸ صبح یادم بنداز دارو بخورم» → ${ex("alarm", day = "tomorrow", hour = 8)}
        کاربر: «نیم ساعت دیگه بهم یادآوری کن چای بخورم» → ${ex("timer", seconds = 1800)}
        کاربر: «شیر و نان بخر» → ${ex("add", list = "shopping", items = "\"شیر\",\"نان\"")}
        کاربر: «چی باید بخرم» → ${ex("show", list = "shopping")}
        کاربر: «به سارا زنگ بزن» → ${ex("none")}
        کاربر: «فردا این موقع بهم خبر بده» → ${ex("clarify", question = "فردا چه ساعتی؟")}
    """.trimIndent()

    fun systemPrompt(): String = SYSTEM

    /**
     * Free-text prompt for the «روزنگار» summary (no grammar): the model tidies the user's
     * daily notes into a short Persian report. Thinking stays off.
     */
    fun summaryPrompt(notes: List<String>, dateLabel: String): String = buildString {
        append("<|im_start|>system\n")
        append("تو دستیاری فارسی‌زبان هستی. یادداشت‌های روز کاربر را به یک گزارش کوتاه، مرتب و روان فارسی تبدیل کن؛ ")
        append("اگر چند کار بوده، آن‌ها را مرتب و دسته‌بندی‌شده بنویس. فقط متن گزارش را بنویس و توضیح اضافه نده.\n/no_think<|im_end|>\n")
        append("<|im_start|>user\nتاریخ: ").append(dateLabel).append("\nیادداشت‌های امروز:\n")
        for (note in notes.take(20)) append("- ").append(note.take(200)).append('\n')
        append("<|im_end|>\n<|im_start|>assistant\n")
    }

    /**
     * Qwen3 ChatML prompt. Thinking is disabled for this turn (`/no_think`), and the grammar
     * forces the assistant to start with `{`, so even an unexpected think block is impossible.
     */
    fun build(request: String, now: LocalDateTime? = null): String {
        val clean = request.replace('\u0000', ' ').trim().take(MAX_REQUEST_CHARS)
        return buildString {
            append("<|im_start|>system\n").append(SYSTEM).append("<|im_end|>\n")
            append("<|im_start|>user\n").append(clean).append("\n/no_think<|im_end|>\n")
            append("<|im_start|>assistant\n")
        }
    }
}
