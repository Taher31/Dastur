package com.shenava.offlineasr.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

class RevisionTest {
    private val now = Instant.parse("2026-12-31T05:00:00Z") // Thursday
    private val engine = CommandEngine(Clock.fixed(now, ZoneOffset.UTC))
    private val at get() = LocalDateTime.ofInstant(now, ZoneOffset.UTC)

    @Test fun `sentence is revised around the old time and parses to the new hour`() {
        val original = "سه‌شنبه ساعت چهار عصر با رضا جلسه دارم"
        val revised = Revision.revise(original, "نه ساعت پنج")!!
        assertEquals("سه شنبه ساعت پنج عصر با رضا جلسه دارم", revised)
        val plan = engine.parse(revised, "") as Plan.Add
        assertEquals(LocalDateTime.of(2027, 1, 5, 17, 0), plan.due)
    }

    @Test fun `correction keeps the day word and adds no hour keyword when present in the fix`() {
        assertEquals(
            "فردا صبح هفت و نیم بیدارم کن",
            Revision.revise("فردا صبح ساعت هفت بیدارم کن", "نه، هفت و نیم"),
        )
        val plan = engine.parse(Revision.revise("فردا صبح ساعت هفت بیدارم کن", "نه هفت و نیم")!!, "")
        assertEquals(Plan.Alarm(at.plusDays(1).withHour(7).withMinute(30)), plan)
    }

    @Test fun `non corrections and drafts without a time are not revised`() {
        assertNull(Revision.revise("فردا ساعت هفت بیدارم کن", "ساعت پنج"))
        assertNull(Revision.revise("فردا ساعت هفت بیدارم کن", "نه"))
        assertNull(Revision.revise("شیر بخر", "نه ساعت پنج"))
        assertNull(Revision.revise("", "نه ساعت پنج"))
        assertEquals("فردا 08:00 بیدارم کن", Revision.revise("فردا ساعت ۰۷:۱۵ بیدارم کن", "نه ۰۸:۰۰"))
    }

    @Test fun `quantity edits and row removal are parsed as their own plans`() {
        assertEquals(Plan.Quantity("شیر", "سه تا"), engine.parse("شیر رو سه تا کن"))
        assertEquals(Plan.Quantity("شیر", "دو کیلو"), engine.parse("شیر رو دو کیلو کن"))
        assertEquals(Plan.Remove(ListKind.SHOPPING, "شیر"), engine.parse("فقط شیر رو حذف کن"))
        assertEquals(Plan.Remove(ListKind.SHOPPING, "نان سنگک"), engine.parse("نان سنگک رو پاک کن"))
    }

    @Test fun `arrival reminder for the shopping list is parsed without the model`() {
        assertEquals(Plan.OnArrival("سوپرمارکت"), engine.parse("وقتی رسیدم سوپرمارکت لیستمو نشون بده"))
        assertEquals(Plan.OnArrival("داروخانه"), engine.parse("وقتی رسیدم به داروخانه لیست خریدمو نشونم بده"))
        assertEquals(Plan.Music("شجریان"), engine.parse("آهنگ شجریان رو پخش کن"))
    }

    @Test fun `journal notes are data, never commands, and the daily log opens by voice or text`() {
        val note = engine.parse("یادداشت کن امروز رفتم بانک. با علی جلسه داشتم؛ شیر خریدم") as Plan.Add
        assertEquals(ListKind.JOURNAL, note.list)
        assertEquals(listOf("امروز رفتم بانک", "با علی جلسه داشتم", "شیر خریدم"), note.items)
        // Commands inside the note text are stored as text only.
        val tricky = engine.parse("یادداشت کن تایمر ۵ دقیقه بذار و آلارم نذار") as Plan.Add
        assertEquals(ListKind.JOURNAL, tricky.list)
        assertEquals(listOf("تایمر ۵ دقیقه بذار و آلارم نذار"), tricky.items)
        assertEquals(Plan.Show(ListKind.JOURNAL), engine.parse("امروز چی کار کردم"))
        assertEquals(Plan.Show(ListKind.JOURNAL), engine.parse("خلاصه امروز"))
    }

    @Test fun `existing commands are not mistaken for list edits`() {
        assertEquals(Plan.Music("شجریان"), engine.parse("آهنگ شجریان رو پخش کن"))
        assertEquals(Plan.Timer(600), engine.parse("تایمر ده دقیقه‌ای بذار"))
        assertEquals(Plan.Control.CANCEL, engine.parse("آلارم نذار"))
        assertEquals("شیر", itemNoun("دو تا شیر"))
        assertEquals("سیب زمینی", itemNoun("یه کیلو سیب زمینی"))
        assertEquals("نون سنگک", itemNoun("نون سنگک"))
        assertEquals("شیر", itemNoun("شیر"))
    }
}
