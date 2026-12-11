package com.suarez.coder.agent

/**
 * Güvenli durdurma sinyali; :app ve :vps-runner ortak kullanır.
 * [code] makine tarafından okunur (bkz. com.suarez.coder.llm.NoticeCode); mesaj metni yalnızca kullanıcı içindir.
 */
open class StopException(message: String, val code: String? = null) : Exception(message)
