package com.shenava.offlineasr.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramRulesTest {
    @Test
    fun usernameNormalizationAcceptsAtPrefixAndLinks() {
        assertEquals("ali_123", TelegramRules.normalizeUsername("@ali_123"))
        assertEquals("ali_123", TelegramRules.normalizeUsername("  ali_123  "))
        assertEquals("ali_123", TelegramRules.normalizeUsername("https://t.me/ali_123"))
        assertEquals("ali_123", TelegramRules.normalizeUsername("t.me/ali_123?x=1"))
        assertNull(TelegramRules.normalizeUsername("ab"))
        assertNull(TelegramRules.normalizeUsername("bad-name"))
        assertNull(TelegramRules.normalizeUsername("@"))
        assertNull(TelegramRules.normalizeUsername("a".repeat(33)))
    }

    @Test
    fun phoneNormalizationAcceptsPersianDigitsAndCountryCodes() {
        assertEquals("+989121234567", TelegramRules.normalizePhone("0098 912-123-4567"))
        assertEquals("+989121234567", TelegramRules.normalizePhone("+98 (912) 123 4567"))
        assertEquals("+989121234567", TelegramRules.normalizePhone("+۹۸۹۱۲۱۲۳۴۵۶۷"))
        assertNull(TelegramRules.normalizePhone("123"))
        assertNull(TelegramRules.normalizePhone("+98abc"))
    }

    @Test
    fun codeAndApiInputValidation() {
        assertEquals("12345", TelegramRules.normalizeCode(" 12-345 "))
        assertEquals("12345", TelegramRules.normalizeCode("۱۲۳۴۵"))
        assertNull(TelegramRules.normalizeCode("12"))
        assertNull(TelegramRules.normalizeCode("12a45"))
        assertEquals(123456, TelegramRules.normalizeApiId(" 123456 "))
        assertNull(TelegramRules.normalizeApiId("0"))
        assertNull(TelegramRules.normalizeApiId("-5"))
        assertEquals("0123456789abcdef0123456789abcdef", TelegramRules.normalizeApiHash("0123456789abcdef0123456789abcdef"))
        assertNull(TelegramRules.normalizeApiHash("short"))
        assertNull(TelegramRules.normalizeApiHash("z".repeat(32)))
    }

    @Test
    fun fileNameSanitizationStripsPathsAndUnsafeCharacters() {
        assertEquals("report_2026_.pdf", TelegramRules.sanitizeFileName("C:\\tmp\\dir/report:2026?.pdf"))
        assertEquals("file", TelegramRules.sanitizeFileName("..."))
        val long = TelegramRules.sanitizeFileName("a".repeat(200) + ".txt")
        assertTrue(long.length <= 120)
        assertTrue(long.endsWith(".txt"))
        assertFalse(long.contains('/'))
    }

    @Test
    fun onlyPrivateChatWithAccessibleHumanRecipientIsAllowed() {
        fun allowed(
            chatPrivate: Boolean = true,
            chatId: Long = 10L,
            chatUser: Long = 20L,
            recipientUser: Long = 20L,
            senderUser: Long = 1L,
            regular: Boolean = true,
            access: Boolean = true,
            support: Boolean = false,
            canSend: Boolean = true,
        ) = TelegramRules.isHumanPrivateRecipient(
            chatIsPrivate = chatPrivate,
            chatId = chatId,
            chatUserId = chatUser,
            recipientUserId = recipientUser,
            senderUserId = senderUser,
            userIsRegular = regular,
            userHasAccess = access,
            userIsSupport = support,
            canSendOk = canSend,
        )

        assertTrue(allowed())
        assertFalse(allowed(chatPrivate = false))
        assertFalse(allowed(chatUser = 21L))
        assertFalse(allowed(recipientUser = 1L, chatUser = 1L))
        assertFalse(allowed(senderUser = 0L))
        assertFalse(allowed(regular = false))
        assertFalse(allowed(access = false))
        assertFalse(allowed(support = true))
        assertFalse(allowed(canSend = false))
        assertFalse(allowed(chatId = 0L))
    }

    @Test
    fun friendlyErrorsMapCommonTelegramFailures() {
        assertTrue(TelegramRules.friendlyTelegramError(400, "PHONE_NUMBER_INVALID").contains("شماره تلفن"))
        assertTrue(TelegramRules.friendlyTelegramError(400, "PHONE_CODE_INVALID").contains("کد تأیید"))
        assertTrue(TelegramRules.friendlyTelegramError(400, "PASSWORD_HASH_INVALID").contains("رمز دومرحله"))
        assertTrue(TelegramRules.friendlyTelegramError(420, "FLOOD_WAIT_30").contains("محدودیت"))
        assertTrue(TelegramRules.friendlyTelegramError(400, "USERNAME_NOT_OCCUPIED").contains("پیدا نشد"))
        assertTrue(TelegramRules.friendlyTelegramError(500, "SOMETHING").contains("SOMETHING"))
    }
}
