package com.suarez.coder.mesh

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer

/**
 * 2. CallGraphContextBundler (1-Hop Çağrı Grafiği Paketleyici).
 *
 * Hedef dosya/sembol için [RepoDependencyGraph] / [SymbolIndexer] (ve isteğe bağlı VPS sembol/arama
 * ucu) üzerinden 1-hop çağıranları ve arayüz imzalarını kompakt kesitler olarak tek seferde
 * [HandoffPacket.callSiteSnippets] ve [HandoffPacket.interfaceContracts] içine enjekte eder.
 */
class CallGraphContextBundler(
    private val graph: RepoDependencyGraph,
    private val indexer: SymbolIndexer = SymbolIndexer(graph),
    private val vpsSearch: (suspend (symbol: String, path: String?) -> String?)? = null,
) {
    suspend fun bundle(
        packet: HandoffPacket,
        focusSymbols: List<String> = emptyList(),
        maxSnippets: Int = 8,
    ): HandoffPacket {
        val contracts = LinkedHashSet<String>(packet.interfaceContracts)
        val snippets = LinkedHashSet<String>(packet.callSiteSnippets)

        val targets = packet.targetFiles.map { it.path }.distinct()
        for (path in targets) {
            val syms = indexer.symbols(path)
            val filtered = if (focusSymbols.isEmpty()) syms else syms.filter { it.name in focusSymbols }
            filtered.take(6).forEach { s ->
                val req = if (s.requiredParams >= 0) "(zorunlu=${s.requiredParams})" else ""
                contracts += "${path.substringAfterLast('/')}:${s.line} ${s.kind} ${s.name}$req"
            }

            val impacts = graph.impact(path, focusSymbols.firstOrNull())
            for (hit in impacts) {
                if (snippets.size >= maxSnippets) break
                val src = graph.source(hit.path)
                val snippetLine = src?.lines()?.getOrNull(hit.line - 1)?.trim().orEmpty().take(120)
                snippets += "${hit.path}:${hit.line} [${hit.kind} ${hit.symbol}] $snippetLine"
            }
        }

        val searchFn = vpsSearch
        if (snippets.size < maxSnippets && searchFn != null) {
            for (sym in focusSymbols.take(2)) {
                if (snippets.size >= maxSnippets) break
                val vpsOut = runCatching { searchFn.invoke(sym, targets.firstOrNull()) }.getOrNull()
                if (!vpsOut.isNullOrBlank()) {
                    vpsOut.lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotBlank() && !it.startsWith("[") }
                        .take(maxSnippets - snippets.size)
                        .forEach { snippets += "[VPS 1-hop] ${it.take(120)}" }
                }
            }
        }

        return packet.copy(
            interfaceContracts = contracts.toList().take(12),
            callSiteSnippets = snippets.toList().take(maxSnippets),
        )
    }
}
