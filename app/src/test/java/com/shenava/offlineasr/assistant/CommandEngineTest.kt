package com.shenava.offlineasr.assistant

import org.junit.Assert.*
import org.junit.Test
import java.time.*

class CommandEngineTest {
    private val engine = CommandEngine(Clock.fixed(Instant.parse("2026-12-30T06:00:00Z"), ZoneOffset.UTC))
    @Test fun preserveMessageBodyAndDoNotExecuteIt() {
        assertEquals(Plan.Draft("مریم", "تایمر ۵ دقیقه‌ای بذار!", true),
            engine.parse("به مریم تو واتساپ بگو تایمر ۵ دقیقه‌ای بذار!"))
    }
    @Test fun oneTurnAtATime() {
        val ask = engine.parse("فردا صبح بیدارم کن") as Plan.Ask
        assertEquals(Plan.Alarm(LocalDateTime.of(2026,12,31,7,15)), engine.parse("هفت و ربع", ask.prefix))
        assertEquals(Plan.Control.CANCEL, engine.parse("لغو", ask.prefix))
        assertTrue(engine.parse("هفت و ربع") is Plan.Ask)
    }
    @Test fun commonRequests() {
        assertEquals(Plan.Music("شجریان"), engine.parse("از آهنگام یه آهنگ از شجریان پخش کن"))
        assertEquals(Plan.Music("فرهاد"), engine.parse("آهنگ فرهاد رو برام پخش کن"))
        assertEquals(Plan.Control.CANCEL, engine.parse("آلارم نذار"))
        assertEquals(Plan.Show(ListKind.WAITING), engine.parse("به کیا پیام دادم که هنوز جواب نگرفتم؟"))
        assertEquals(Plan.Contact("سارا", "09123456789"), engine.parse("شماره ۰۹۱۲۳۴۵۶۷۸۹ رو به اسم سارا ذخیره کن"))
        assertEquals(Plan.Add(ListKind.SHOPPING, listOf("دو تا شیر","یه کیلو سیب زمینی","نون سنگک")),
            engine.parse("دو تا شیر، یه کیلو سیب‌زمینی و نون سنگک می‌خوام بخرم"))
    }
}
