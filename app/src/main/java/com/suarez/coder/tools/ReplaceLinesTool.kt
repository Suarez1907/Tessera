package com.suarez.coder.tools

import com.suarez.coder.evolution.FuzzyPatchRepairEngine
import com.suarez.coder.llm.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Küçük/ücretsiz modeller için replace_lines: SEARCH metni yazmadan yalnızca satır numaralarıyla düzenleme.
 * Uygulamadan önce parantez/truncation kontrolünden geçer (CompiledGuardEngine kapılarıyla aynı ciddiyette).
 */
object ReplaceLinesTool {
    private val engine = FuzzyPatchRepairEngine()

    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)

    val spec: ToolSpec = ToolSpec(
        "replace_lines",
        "Küçük/ücretsiz modeller için satır aralığı yazar: SEARCH metnini birebir kopyalamadan yalnızca satır numaralarını ver. " +
            "Uygulamadan önce parantez/truncation ve sembol/imza kapılarından geçer; diff uygulanamadığında bu aracı kullan.",
        JSONObject().put("type", "object").put("properties", JSONObject()
            .put("repo", str("Repo, sahip/isim biçiminde"))
            .put("branch", str("Hedef branch"))
            .put("base_branch", str("Branch yoksa kaynağı"))
            .put("path", str("Dosya yolu"))
            .put("start_line", int("İlk satır (1 tabanlı, dahil)"))
            .put("end_line", int("Son satır (dahil, isteğe bağlı; boşsa yalnızca start_line değişir)"))
            .put("new_content", str("Aralığın yerine yazılacak TAM içerik (satır sonları dahil)"))
            .put("message", str("Commit mesajı"))
        ).put("required", JSONArray(listOf("branch", "path", "start_line", "new_content"))),
    )

    fun apply(original: String, startLine: Int, endLine: Int?, newContent: String): FuzzyPatchRepairEngine.LineResult =
        engine.replaceLines(original, startLine, endLine, newContent)
}
