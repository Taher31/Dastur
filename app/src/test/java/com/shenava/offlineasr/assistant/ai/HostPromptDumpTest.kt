package com.shenava.offlineasr.assistant.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Writes the exact prompts and GBNF grammar that the app sends to llama.cpp, so the host-side
 * model evaluation runs the same bytes the app produces.
 */
class HostPromptDumpTest {
    @Test fun dumpPromptsForHostEvaluation() {
        val resources = File("src/test/resources")
        val requests = File(resources, "host_requests.txt")
        if (!requests.isFile) return
        val out = File("build/host/prompts")
        out.mkdirs()
        out.listFiles()?.forEach { it.delete() }
        val lines = requests.readLines().map { it.trim() }.filter { it.isNotEmpty() }
        assertTrue(lines.size >= 10)
        lines.forEachIndexed { index, line ->
            File(out, "%02d.txt".format(index)).writeText(LlmPrompt.build(line), Charsets.UTF_8)
        }
        File(out.parentFile, "grammar.gbnf").writeText(LlmPrompt.GRAMMAR, Charsets.UTF_8)
        // Sanity: prompt contains the system examples and the user line plus the chat markers.
        val first = File(out, "00.txt").readText()
        assertEquals(3, Regex("<\\|im_start\\|>").findAll(first).count())
        assertTrue(first.endsWith("<|im_start|>assistant\n"))
        assertTrue(first.contains(lines[0]))
    }
}
