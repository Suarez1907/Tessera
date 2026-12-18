package com.suarez.coder.vps.batch

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

class BatchReadToolsTest {
    private fun files(vararg items: Any): JSONObject = JSONObject().put("files", JSONArray(items.toList()))

    private fun queries(vararg items: Any): JSONObject = JSONObject().put("queries", JSONArray(items.toList()))

    // ---------------------------------------------------------------- planlama ve doğrulama

    @Test
    fun read_without_files_array_is_fatal_for_whole_call() {
        val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, JSONObject())
        val out = BatchReadTools.runSequential(plan) { error("invoke çağrılmamalı") }
        assertTrue(out.startsWith("ARAÇ HATASI (batch_read_files): 'files' dizisi gerekli"))
        assertEquals(0, plan.targets.size)
    }

    @Test
    fun unknown_batch_tool_name_is_fatal() {
        val out = BatchReadTools.runSequential(BatchReadTools.plan("batch_write", JSONObject())) { "" }
        assertTrue(out.startsWith("ARAÇ HATASI (batch_write)"))
    }

    @Test
    fun read_caps_files_per_call_and_reports_skipped_files() {
        val names = (1..12).map { "F$it.kt" }
        val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files(*names.toTypedArray()))
        assertEquals(BatchReadTools.MAX_FILES_PER_CALL, plan.targets.size)
        assertEquals(
            "F10.kt",
            plan.targets
                .last()
                .args
                .getString("path"),
        )
        assertTrue(plan.notes.single().contains("atlandı"))
    }

    @Test
    fun read_item_errors_are_isolated_per_target() {
        val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files("ok.kt", JSONObject().put("path", ""), 42))
        assertEquals(3, plan.targets.size)
        assertEquals("'path' boş olamaz", plan.targets[1].error)
        assertEquals("dosya öğesi nesne veya metin olmalı", plan.targets[2].error)

        val out = BatchReadTools.runSequential(plan) { "1: content" }
        assertTrue(out.startsWith("batch_read_files: 3 hedef, 1 tamam, 2 hata"))
        assertTrue(out.contains("=== ok.kt:1-120 ===\n1: content"))
        assertTrue(out.contains("ARAÇ HATASI (read_file): 'path' boş olamaz"))
    }

    @Test
    fun read_merges_duplicate_windows_inside_one_batch() {
        val plan =
            BatchReadTools.plan(
                BatchReadTools.READ_FILES,
                files("A.kt", "A.kt", JSONObject().put("path", "A.kt").put("start_line", 1)),
            )
        assertEquals(1, plan.targets.size)
        assertEquals(2, plan.notes.size)
        assertTrue(plan.notes.all { it.contains("tekrar okunmadı") })
    }

    @Test
    fun read_default_window_is_capped_and_marked_capped() {
        val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files(JSONObject().put("path", "A.kt").put("start_line", 10)))
        val t = plan.targets.single()
        assertEquals(129, t.windowEnd)
        assertTrue(t.capped)
        assertEquals(10, t.args.getInt("start_line"))
        assertEquals(129, t.args.getInt("end_line"))
    }

    @Test
    fun read_line_cap_is_clamped_to_hard_maximum() {
        val args = files("A.kt").put("max_lines_per_file", 9_999)
        val t = BatchReadTools.plan(BatchReadTools.READ_FILES, args).targets.single()
        assertEquals(BatchReadTools.MAX_LINES_PER_FILE, t.windowEnd)
    }

    @Test
    fun read_explicit_range_inside_cap_is_not_marked_capped() {
        val t =
            BatchReadTools
                .plan(BatchReadTools.READ_FILES, files(JSONObject().put("path", "A.kt").put("start_line", 1).put("end_line", 20)))
                .targets
                .single()
        assertEquals(20, t.windowEnd)
        assertFalse(t.capped)
    }

    @Test
    fun read_end_before_start_is_a_per_file_error() {
        val t =
            BatchReadTools
                .plan(BatchReadTools.READ_FILES, files(JSONObject().put("path", "A.kt").put("start_line", 50).put("end_line", 10)))
                .targets
                .single()
        assertTrue(t.error!!.contains("küçük olamaz"))
    }

    @Test
    fun grep_dedupes_queries_and_caps_query_count() {
        val many = (1..10).map { "q$it" } + listOf("q1")
        val plan = BatchReadTools.plan(BatchReadTools.GREP, queries(*many.toTypedArray()))
        assertEquals(BatchReadTools.MAX_QUERIES_PER_CALL, plan.targets.size)
        assertTrue(plan.notes.any { it.contains("kalanı atlandı") })

        val dup = BatchReadTools.plan(BatchReadTools.GREP, queries("foo", "foo"))
        assertEquals(1, dup.targets.size)
        assertTrue(dup.notes.single().contains("tekrar aranmadı"))
    }

    @Test
    fun grep_blank_query_is_a_per_query_error() {
        val plan = BatchReadTools.plan(BatchReadTools.GREP, queries("  ", "ok"))
        assertEquals("sorgu boş olamaz", plan.targets[0].error)
        assertEquals("ok", plan.targets[1].args.getString("query"))
        assertEquals(".", plan.targets[1].args.getString("path"))
    }

    // ---------------------------------------------------------------- çıktı şekillendirme

    @Test
    fun read_shaping_drops_widened_lines_and_emits_continuation() {
        val t = readTarget(windowEnd = 3, capped = true)
        val out = BatchReadTools.shapeRead(t, "1: a\n2: b\n3: c\n4: d\n5: e")
        assertFalse(out.contains("4: d"))
        assertTrue(out.endsWith("[KESİLDİ: satır sınırı 3; devamı için start_line=4]"))
    }

    @Test
    fun read_shaping_keeps_eof_marker_and_adds_no_continuation_at_file_end() {
        val t = readTarget(windowEnd = 5, capped = true)
        val out = BatchReadTools.shapeRead(t, "1: a\n2: b\n[EOF - line 2 of 2]")
        assertTrue(out.contains("[EOF - line 2 of 2]"))
        assertFalse(out.contains("KESİLDİ"))
    }

    @Test
    fun read_shaping_without_numbered_lines_passes_dedup_text_through() {
        val t = readTarget(windowEnd = 5, capped = true)
        val unchanged = "[UNCHANGED since step 2] A.kt içeriği değişmedi."
        assertEquals(unchanged, BatchReadTools.shapeRead(t, unchanged))
    }

    @Test
    fun grep_shaping_caps_hits_per_query_and_reports_remainder() {
        val out = BatchReadTools.shapeSearch("a.kt:1: x\na.kt:2: y\na.kt:3: z", maxHits = 2)
        assertTrue(out.contains("a.kt:2: y"))
        assertFalse(out.contains("a.kt:3: z"))
        assertTrue(out.contains("[+1 eşleşme daha"))
    }

    @Test
    fun grep_shaping_keeps_no_match_and_rg_truncation_marker() {
        assertEquals("Eşleşme bulunamadı: foo", BatchReadTools.shapeSearch("Eşleşme bulunamadı: foo", 5))
        val marker = com.suarez.coder.vps.VpsLocalTools.RG_SEARCH_TRUNCATED_MARKER
        val out = BatchReadTools.shapeSearch("a.kt:1: x\n$marker", maxHits = 5)
        assertTrue(out.endsWith(marker))
    }

    @Test
    fun per_target_character_budget_clips_each_section() {
        val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files(*(1..10).map { "F$it.kt" }.toTypedArray()))
        val big = "1: " + "x".repeat(10_000)
        val out = BatchReadTools.runSequential(plan) { big }
        val perTarget = BatchReadTools.MAX_OUTPUT_CHARS / 10
        assertTrue(out.contains("[KESİLDİ: hedef başına $perTarget karakter sınırı]"))
        assertTrue("toplam çıktı bütçeyi aşmamalı: ${out.length}", out.length <= BatchReadTools.MAX_OUTPUT_CHARS + 2_000)
    }

    // ---------------------------------------------------------------- paralel çalıştırma

    @Test
    fun parallel_execution_is_bounded_and_actually_overlaps() =
        runBlocking {
            val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files(*(1..6).map { "F$it.kt" }.toTypedArray()))
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            BatchReadTools.runParallel(plan) { target ->
                val now = active.incrementAndGet()
                maxActive.updateAndGet { maxOf(it, now) }
                delay(60)
                active.decrementAndGet()
                "1: ${target.label}"
            }
            assertTrue("eşzamanlılık tavanı aşıldı: ${maxActive.get()}", maxActive.get() <= BatchReadTools.MAX_PARALLEL_TARGETS)
            assertTrue("hedefler paralel koşmalıydı: ${maxActive.get()}", maxActive.get() >= 2)
        }

    @Test
    fun parallel_output_keeps_plan_order_despite_reversed_completion() =
        runBlocking {
            val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files("A.kt", "B.kt", "C.kt"))
            val out =
                BatchReadTools.runParallel(plan) { target ->
                    val idx = listOf("A.kt", "B.kt", "C.kt").indexOfFirst { target.label.startsWith(it) }
                    delay((3 - idx) * 30L)
                    "1: body-${target.label}"
                }
            val a = out.indexOf("=== A.kt:")
            val b = out.indexOf("=== B.kt:")
            val c = out.indexOf("=== C.kt:")
            assertTrue(a in 0 until b && b < c)
        }

    @Test
    fun one_failing_target_does_not_affect_other_targets() =
        runBlocking {
            val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files("A.kt", "B.kt", "C.kt"))
            val out =
                BatchReadTools.runParallel(plan) { target ->
                    if (target.label.startsWith("B.kt")) throw IllegalStateException("boom")
                    "1: ok-${target.label}"
                }
            assertTrue(out.startsWith("batch_read_files: 3 hedef, 2 tamam, 1 hata"))
            assertTrue(out.contains("ARAÇ HATASI (read_file): boom"))
            assertTrue(out.contains("1: ok-A.kt"))
            assertTrue(out.contains("1: ok-C.kt"))
        }

    @Test
    fun sequential_and_parallel_produce_identical_output() =
        runBlocking {
            val plan = BatchReadTools.plan(BatchReadTools.GREP, queries("alpha", "beta", "gamma"))
            val invoke: (BatchReadTools.Target) -> String = { t -> "x.kt:1: ${t.args.getString("query")}" }
            val seq = BatchReadTools.runSequential(plan, invoke)
            val par = BatchReadTools.runParallel(plan) { invoke(it) }
            assertEquals(seq, par)
        }

    @Test
    fun parallel_invocations_each_see_their_own_target() =
        runBlocking {
            val plan = BatchReadTools.plan(BatchReadTools.READ_FILES, files("A.kt", "B.kt", "C.kt", "D.kt"))
            val seen = ConcurrentLinkedQueue<String>()
            BatchReadTools.runParallel(plan) { target ->
                seen += target.args.getString("path")
                delay(10)
                "1: ok"
            }
            assertEquals(setOf("A.kt", "B.kt", "C.kt", "D.kt"), seen.toSet())
            assertEquals(4, seen.size)
        }

    @Test
    fun schema_fragments_declare_required_shapes() {
        val reads = BatchReadTools.readFilesSchemaProperties()
        assertNotNull(
            reads
                .getJSONObject("files")
                .getJSONObject("items")
                .getJSONObject("properties")
                .optJSONObject("start_line"),
        )
        assertEquals(
            BatchReadTools.MAX_QUERIES_PER_CALL,
            BatchReadTools.grepSchemaProperties().getJSONObject("queries").getInt("maxItems"),
        )
    }
}

/** Test-only shorthand for a shaping target with a read window. */
private fun readTarget(
    windowEnd: Int,
    capped: Boolean,
): BatchReadTools.Target =
    BatchReadTools.Target(label = "T", toolName = "read_file", args = JSONObject(), windowEnd = windowEnd, capped = capped)
