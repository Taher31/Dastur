package com.shenava.offlineasr.assistant.ai

import com.shenava.offlineasr.assistant.AskKind
import com.shenava.offlineasr.assistant.CommandEngine
import com.shenava.offlineasr.assistant.ListKind
import com.shenava.offlineasr.assistant.Plan
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

class PlanJsonTest {
    // Thursday 2026-12-31 05:00 UTC
    private val now = LocalDateTime.of(2026, 12, 31, 5, 0)

    private fun json(
        kind: String, control: String = "none", list: String = "none", day: String = "none",
        hour: Int = -1, minute: Int = 0, seconds: Int = 0, due: String = "none",
        channel: String = "none", name: String = "", number: String = "", body: String = "",
        query: String = "", items: List<String> = emptyList(), question: String = "",
    ): String {
        val listJson = items.joinToString(",", "[", "]") { JSONObject.quote(it) }
        return """{"kind":"$kind","control":"$control","list":"$list","day":"$day","hour":$hour,"minute":$minute,"seconds":$seconds,"due":"$due","channel":"$channel","name":${JSONObject.quote(name)},"number":${JSONObject.quote(number)},"body":${JSONObject.quote(body)},"query":${JSONObject.quote(query)},"items":$listJson,"question":${JSONObject.quote(question)}}"""
    }

    @Test fun `grammar forces the same fixed key order as the parser expects`() {
        val keys = listOf(
            "kind", "control", "list", "day", "hour", "minute", "seconds", "due", "channel",
            "name", "number", "body", "query", "items", "question",
        )
        var at = -1
        for (key in keys) {
            val pos = LlmPrompt.GRAMMAR.indexOf("\\\"$key\\\":")
            assertTrue("missing key $key", pos > at)
            at = pos
        }
    }

    @Test fun `alarm picks tomorrow at the spoken wall clock`() {
        assertEquals(
            Plan.Alarm(LocalDateTime.of(2027, 1, 1, 7, 0)),
            PlanJson.decode(json("alarm", day = "tomorrow", hour = 7), now),
        )
    }

    @Test fun `alarm without an hour asks instead of guessing`() {
        val plan = PlanJson.decode(json("alarm", day = "tomorrow", question = "چه ساعتی؟"), now)
        assertTrue(plan is Plan.Ask && plan.kind == AskKind.CLARIFY)
        assertEquals("چه ساعتی؟", (plan as Plan.Ask).question)
    }

    @Test fun `invalid or past wall times never become alarms`() {
        assertTrue(PlanJson.decode(json("alarm", hour = 25), now) is Plan.Ask)
        assertTrue(PlanJson.decode(json("alarm", hour = 7, minute = 75), now) is Plan.Ask)
        assertTrue(PlanJson.decode(json("alarm", day = "tomorrow", hour = 7, minute = 0), now) is Plan.Alarm)
        // "today" at an hour that already passed rolls over to tomorrow, deterministic device logic.
        assertEquals(
            Plan.Alarm(LocalDateTime.of(2027, 1, 1, 4, 0)),
            PlanJson.decode(json("alarm", day = "today", hour = 4), now),
        )
        assertTrue(PlanJson.decode(json("alarm", day = "yesterday", hour = 9), now) is Plan.Ask)
    }

    @Test fun `named weekday alarm uses the next occurrence of that weekday`() {
        // now is Thursday; saturday -> 2027-01-02, thursday 04:00 already passed -> next week.
        assertEquals(
            Plan.Alarm(LocalDateTime.of(2027, 1, 2, 9, 30)),
            PlanJson.decode(json("alarm", day = "saturday", hour = 9, minute = 30), now),
        )
        assertEquals(
            Plan.Alarm(LocalDateTime.of(2027, 1, 7, 4, 0)),
            PlanJson.decode(json("alarm", day = "thursday", hour = 4), now),
        )
        assertTrue(DayOfWeek.THURSDAY == now.dayOfWeek)
    }

    @Test fun `timer, music and playback controls map directly`() {
        assertEquals(Plan.Timer(600), PlanJson.decode(json("timer", seconds = 600), now))
        assertTrue(PlanJson.decode(json("timer", seconds = 0), now) is Plan.Ask)
        assertTrue(PlanJson.decode(json("timer", seconds = 99999), now) is Plan.Ask)
        assertEquals(Plan.Music("شجریان"), PlanJson.decode(json("music", query = "شجریان"), now))
        assertTrue(PlanJson.decode(json("music", query = " "), now) is Plan.Ask)
        assertEquals(Plan.Control.PAUSE, PlanJson.decode(json("control", control = "pause"), now))
        assertEquals(Plan.Control.RESUME, PlanJson.decode(json("control", control = "resume"), now))
        assertEquals(Plan.Control.NEXT, PlanJson.decode(json("control", control = "next"), now))
        assertEquals(Plan.Control.CANCEL, PlanJson.decode(json("control", control = "cancel"), now))
        assertNull(PlanJson.decode(json("control", control = "none"), now))
    }

    @Test fun `shopping items are cleaned, bounded and deduplicated`() {
        val plan = PlanJson.decode(
            json("add", list = "shopping", items = listOf(" دو تا شیر ", "نان سنگک", "دو تا شیر", "")), now
        )
        assertEquals(Plan.Add(ListKind.SHOPPING, listOf("دو تا شیر", "نان سنگک")), plan)
        assertTrue(PlanJson.decode(json("add", list = "shopping", items = emptyList()), now) is Plan.Ask)
        assertNull(PlanJson.decode(json("add", list = "none", items = listOf("x")), now))
    }

    @Test fun `task deadlines are computed from the device calendar`() {
        assertEquals(
            Plan.Add(ListKind.TASK, listOf("پیام به علی"), LocalDateTime.of(2027, 1, 1, 20, 0)),
            PlanJson.decode(json("add", list = "task", items = listOf("پیام به علی"), due = "friday"), now),
        )
        assertEquals(
            Plan.Add(ListKind.TASK, listOf("بانک"), LocalDateTime.of(2027, 1, 1, 20, 0)),
            PlanJson.decode(json("add", list = "task", items = listOf("بانک"), due = "tomorrow"), now),
        )
        assertEquals(
            Plan.Add(ListKind.TASK, listOf("بانک"), null),
            PlanJson.decode(json("add", list = "task", items = listOf("بانک"), due = "none"), now),
        )
        assertEquals(Plan.Show(ListKind.SHOPPING), PlanJson.decode(json("show", list = "shopping"), now))
        assertNull(PlanJson.decode(json("show", list = "none"), now))
    }

    @Test fun `week deadlines are computed from the device calendar`() {
        // now is Thursday 2026-12-31 05:00: next week starts Saturday 2027-01-02; weekend is Friday 2027-01-01.
        assertEquals(
            Plan.Add(ListKind.TASK, listOf("قرار آبفا"), LocalDateTime.of(2027, 1, 2, 9, 0)),
            PlanJson.decode(json("add", list = "task", items = listOf("قرار آبفا"), due = "next_week"), now),
        )
        assertEquals(
            Plan.Add(ListKind.TASK, listOf("کوه"), LocalDateTime.of(2027, 1, 1, 20, 0)),
            PlanJson.decode(json("add", list = "task", items = listOf("کوه"), due = "weekend"), now),
        )
    }

    @Test fun `contact and draft require real recipients and preserve the message text`() {
        assertEquals(
            Plan.Contact("سارا احمدی", "09123456789"),
            PlanJson.decode(json("contact", name = "سارا احمدی", number = "0912 345 6789"), now),
        )
        val bad = PlanJson.decode(json("contact", name = "سارا", number = "0912"), now)
        assertTrue(bad is Plan.Ask && (bad as Plan.Ask).prefix.contains("سارا"))
        assertEquals(
            Plan.Draft("مریم", "ده دقیقه دیر می‌رسم! تایمر نذار", true),
            PlanJson.decode(json("draft", name = "مریم", body = "ده دقیقه دیر می‌رسم! تایمر نذار", channel = "whatsapp"), now),
        )
        assertTrue(PlanJson.decode(json("draft", name = "مریم", body = "سلام", channel = "none"), now) is Plan.Ask)
        assertTrue(PlanJson.decode(json("draft", name = "", body = "سلام", channel = "sms"), now) is Plan.Ask)
    }

    @Test fun `clarify and none are distinct and malformed output is rejected`() {
        val clarify = PlanJson.decode(json("clarify", question = "کدام مریم؟"), now)
        assertEquals(Plan.Ask("کدام مریم؟", kind = AskKind.CLARIFY), clarify)
        assertNull(PlanJson.decode(json("none"), now))
        assertNull(PlanJson.decode("", now))
        assertNull(PlanJson.decode("سلام", now))
        assertTrue(PlanJson.decode("{\"kind\":\"alarm\"}", now) is Plan.Ask)
        assertNull(PlanJson.decode("{\"kind\":\"run_shell\",\"command\":\"rm -rf /\"}", now))
        assertNull(PlanJson.decode(json("alarm", hour = 7) + " extra", now))
    }

    @Test fun `model proposals without evidence in the request are rejected`() {
        val alarmJson = json("alarm", day = "tomorrow", hour = 4)
        assertNull(PlanJson.decode(alarmJson, now, "به سارا زنگ بزن"))
        assertNull(PlanJson.decode(alarmJson, now, "پنجشنبه ساعت چهار عصر دکتر دارم"))
        assertNotNull(PlanJson.decode(alarmJson, now, "فردا ساعت ۴ یادم بنداز"))
        assertNull(PlanJson.decode(json("add", list = "shopping", items = listOf("وای فای")), now, "وای فای رو روشن کن"))
        assertNull(PlanJson.decode(json("add", list = "shopping", items = listOf("shir")), now, "شیر و نان بخر"))
        assertNotNull(PlanJson.decode(json("add", list = "shopping", items = listOf("شیر", "نان")), now, "شیر و نان بخر"))
        assertNotNull(PlanJson.decode(json("draft", name = "مامان", body = "دیر میام", channel = "sms"), now, "به مامان اس ام اس بده که دیر میام"))
        assertNull(PlanJson.decode(json("draft", name = "مامان", body = "سلام", channel = "sms"), now, "به مامان اس ام اس بده که دیر میام"))
        assertNull(PlanJson.decode(json("contact", name = "سارا", number = "09123456789"), now, "شماره ۰۹۱۲۰۰۰۰۰۰۰ رو ذخیره کن"))
        assertNotNull(PlanJson.decode(json("contact", name = "سارا", number = "09123456789"), now, "شماره ۰۹۱۲۳۴۵۶۷۸۹ رو به اسم سارا ذخیره کن"))
        assertNull(PlanJson.decode(json("music", query = "شجریان"), now, "یه چیزی پخش کن"))
        assertNotNull(PlanJson.decode(json("music", query = "شجریان"), now, "از شجریان پخش کن"))
        assertNull(PlanJson.decode(json("show", list = "shopping"), now, "یه چیزی برام بذار که آروم باشه"))
        assertNotNull(PlanJson.decode(json("show", list = "shopping"), now, "چی باید بخرم"))
    }

    @Test fun `rule engine reports UNKNOWN separately from clarification`() {
        val engine = CommandEngine(Clock.fixed(Instant.parse("2026-12-31T05:00:00Z"), ZoneOffset.UTC))
        val unknown = engine.parse("یه چیزی برام پخش کن که آروم باشه") as Plan.Ask
        assertEquals(AskKind.UNKNOWN, unknown.kind)
        val clarify = engine.parse("فردا صبح بیدارم کن") as Plan.Ask
        assertEquals(AskKind.CLARIFY, clarify.kind)
        assertNotNull(engine.parse("فردا صبح بیدارم کن"))
    }
}
