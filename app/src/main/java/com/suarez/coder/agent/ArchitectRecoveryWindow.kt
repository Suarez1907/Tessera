package com.suarez.coder.agent

/**
 * Watchdog Seviye 2 (`HandoffToLockedArchitect`) sınırlı cerrahi Mimar devri penceresi.
 *
 * Kilitli Mimar devreye girdiğinde tüm kalan oturumu pahalı modelle bitirmek yerine en fazla
 * [Agent.MAX_ARCHITECT_RECOVERY_TURNS] cerrahi tur çalışır; ilk başarılı yama sonrası pencere
 * erken kapanır. Pencere kapandığında kontrol ucuz/sabit-planlı Uygulayıcı (`worker`/`agent`)
 * modeline geri devredilir. `locked = true` kuralı korunur: Mimar modeli asla değiştirilmez,
 * yalnızca aktif yürütücü rolü geri döner.
 *
 * Saf ve deterministik durum makinesi — birim testleri saat/ağ gerektirmez.
 */
class ArchitectRecoveryWindow(private val maxTurns: Int = Agent.MAX_ARCHITECT_RECOVERY_TURNS) {
    /** Kalan cerrahi Mimar turu; 0 = pencere kapalı (kontrol Uygulayıcıda). */
    var turnsLeft: Int = 0
        private set

    private var patchSucceeded = false

    val active: Boolean get() = turnsLeft > 0

    /** Watchdog Seviye 2 devri: pencereyi açar (önceki pencere varsa sıfırlanır). */
    fun start() {
        turnsLeft = maxTurns
        patchSucceeded = false
    }

    /** Cerrahi kurtarma sırasında ilk başarılı yama: pencere bir sonraki tur başında erken kapanır. */
    fun recordSuccessfulPatch() {
        if (active) patchSucceeded = true
    }

    /**
     * Her tur başında çağrılır. Aktif pencerede bir tur tüketir; bütçe tükendiğinde veya ilk
     * başarılı yama işlendiğinde `true` döner → kontrol Uygulayıcıya geri devredilmelidir.
     */
    fun onTurnStart(): Boolean {
        if (!active) return false
        turnsLeft--
        if (turnsLeft == 0 || patchSucceeded) {
            turnsLeft = 0
            patchSucceeded = false
            return true
        }
        return false
    }
}
