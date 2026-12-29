package com.shenava.offlineasr.assistant.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDateTime

/**
 * Replays JSON captured from the real Qwen3-0.6B Q4_K_M model (see scripts/host-eval.ps1 and the
 * committed model_fixtures.tsv) through the same parser the app uses. This checks the model's
 * actual output distribution against PlanJson without needing a device in the loop.
 */
class RealModelFixturesTest {
    // Friday 2027-01-01 09:00, the instant used when the fixtures were captured.
    private val now = LocalDateTime.of(2027, 1, 1, 9, 0)

    private data class Row(val request: String, val raw: String, val expected: String)

    private fun rows(): List<Row> {
        val file = File("src/test/resources/model_fixtures.tsv")
        assertTrue("missing $file", file.isFile)
        return file.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("request\t") }
            .map { line ->
                val parts = line.split('\t')
                assertEquals("bad fixture row: $line", 3, parts.size)
                Row(parts[0], parts[1], parts[2])
            }
    }

    @Test fun modelOutputsDecodeToTheExpectedPlans() {
        val rows = rows()
        assertTrue("expected at least 12 fixtures, got ${rows.size}", rows.size >= 12)
        val failures = ArrayList<String>()
        for (row in rows) {
            // Full app path: grammar-shaped JSON plus the deterministic evidence check.
            val plan = PlanJson.decode(row.raw, now, row.request)
            val actual = plan?.toString() ?: "null"
            if (actual != row.expected) failures += "${row.request}\n  raw: ${row.raw}\n  expected: ${row.expected}\n  actual:   $actual"
        }
        assertTrue("model fixture mismatches:\n" + failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun everyFixtureRawIsGrammarShaped() {
        for (row in rows()) {
            assertTrue("not a single JSON object: ${row.raw}", row.raw.startsWith("{") && row.raw.endsWith("}"))
            assertTrue("contains whitespace/newline: ${row.raw}", !row.raw.contains('\n'))
        }
    }
}
