package com.suarez.coder.agent

/**
 * Yazma öncesi deterministik kapı: bir dosya bu oturumda okunmadıysa yazma engellenir.
 * Amaç küçük modellerin dosyayı tahminle değiştirmesini \$0 maliyetle durdurmak; jest ve model çağrısı yoktur.
 * Yeni dosya (exists=false) ve NOTES gibi otomatik eklenen dosyalar kapıdan muaftır.
 */
class ReadBeforeWriteGate {
    private val read = LinkedHashSet<String>()

    fun markRead(path: String) { read += norm(path) }

    fun readPaths(): Set<String> = read.toSet()

    fun reset() = read.clear()

    /** Engel metni; dosya okunduysa, yeni ise veya kapı kapalıysa null. */
    fun block(path: String, exists: Boolean, enabled: Boolean = true): String? {
        if (!enabled || !exists) return null
        val k = norm(path)
        if (k in read) return null
        return "Okunmamış dosya yazılamaz: $path. Önce github_read_file (veya read_symbol) ile oku, " +
            "sonra aynı dosyayı değiştir. Tahminle yazma engellendi."
    }

    private fun norm(p: String) = p.trim().removePrefix("./")
}
