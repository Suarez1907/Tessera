package com.suarez.coder.evolution

/**
 * Küçük/ücretsiz modellerde büyük (>100 satır) dosya yazımı için
 * önce-iskelet-sonra-doldur akışını dayatır. İskelet, replace_lines ile doldurulur.
 */
object SkeletonFirstWriter {

    data class Skeleton(
        val pkg: String,
        val imports: List<String>,
        val signatures: List<String>,
    )

    fun skeletonFor(path: String, freeOrSmallModel: Boolean, estimatedBodyLines: Int): Skeleton? {
        if (!freeOrSmallModel || estimatedBodyLines <= 100) return null

        val file = path.trimEnd('/').substringAfterLast('/')
        val pkg = path.substringBeforeLast('/').replace('/', '.')
        val typeName = file.removeSuffix(".kt").substringBefore('.')
        val signatures = listOf(
            "class $typeName {",
            "fun placeholder(): Unit = TODO()",
        )
        return Skeleton(pkg, emptyList(), signatures)
    }
}
