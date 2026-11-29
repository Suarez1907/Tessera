package com.suarez.coder.harness

/**
 * Deterministik anti-döngü kesicisi: aynı araç çağrısı (ad + argümanlar) art arda [limit] kez tekrarlanırsa
 * oturum durur. Amaç küçük modelin aynı başarısız çağrıyı 40 tur boyunca tekrarlamasını \$0 maliyetle kesmek.
 * [OscillationBreaker] dosya içeriğine bakar; bu sınıf araç çağrısına bakar.
 */
class AntiLoopCircuitBreaker(private val limit: Int = DEFAULT_LIMIT) {
    data class Decision(val blocked: Boolean, val repeats: Int, val key: String)

    private var lastKey: String? = null
    private var repeats = 0

    fun observe(tool: String, args: String): Decision {
        val key = fingerprint(tool, args)
        if (key == lastKey) repeats++ else { lastKey = key; repeats = 1 }
        return Decision(repeats >= limit, repeats, key)
    }

    fun reset() { lastKey = null; repeats = 0 }

    fun blockMessage(tool: String, repeats: Int): String =
        "Aynı araç çağrısı $repeats kez tekrarlandı ($tool). Döngü kesicisi durdu: " +
            "aynı yolu tekrar deneme; dosyayı yeniden oku veya farklı bir araç/kullanım seç."

    companion object {
        const val DEFAULT_LIMIT = 3

        /** Argüman sırası aynı kalır: JSON metni olduğu gibi özetlenir. */
        fun fingerprint(tool: String, args: String): String =
            tool + "|" + args.replace("\n", " ").trim()
    }
}
