package com.shenava.offlineasr.assistant.ai

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.time.LocalDateTime

/**
 * Developer helper: pairs host llama.cpp outputs (app/build/host/out/NN.txt) with the requests
 * and prints the decoded plan. Not a committed fixture by itself; the curated result lives in
 * src/test/resources/model_fixtures.tsv and is asserted by [RealModelFixturesTest].
 */
class HostFixtureDraftTest {
    @Test fun draftFixturesFromHostOutputs() {
        val outDir = File("build/host/out")
        val requests = File("src/test/resources/host_requests.txt")
        assumeTrue("host outputs not generated yet", outDir.isDirectory && requests.isFile)
        val now = LocalDateTime.of(2027, 1, 1, 9, 0)
        val lines = requests.readLines().filter { it.isNotBlank() }
        val sb = StringBuilder("request\traw\texpected\n")
        var produced = 0
        lines.forEachIndexed { i, request ->
            val raw = File(outDir, "%02d.txt".format(i)).takeIf { it.isFile }?.readText()?.trim()?.trimStart('\uFEFF').orEmpty()
            if (raw.isEmpty()) return@forEachIndexed
            produced++
            val plan = PlanJson.decode(raw, now, request)
            sb.append(request).append('\t').append(raw).append('\t').append(plan?.toString() ?: "null").append('\n')
        }
        assertTrue(produced > 0)
        File("build/host/fixtures_draft.tsv").writeText(sb.toString(), Charsets.UTF_8)
    }
}
