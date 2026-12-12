package io.github.audiz.fckcensor

/**
 * Режим работы модуля (аналог AiFilterMode у аддона AiBlacklist).
 * Хранение — через штатный механизм настроек YamSync (см. интеграционный патч);
 * здесь только кроссплатформенное представление.
 */
enum class FckCensorMode(val title: String) {
    OFF("Выключено"),
    AUDIO_ONLY("Только аудио (упрощённый)"),
    FULL("Полный (метаданные + аудио)"),
}

/**
 * Пользовательский уровень управления расцензурированием (экран настроек).
 * Маппится на [FckCensorSettings.mode]/[FckCensorSettings.aggressive].
 */
enum class FckCensorControl(val title: String, val summary: String) {
    OFF(
        "Выключено",
        "Приложение работает как обычный клиент Яндекс Музыки: ни база, ни внешние источники не используются.",
    ),
    DATABASE(
        "Только база FckCensorData",
        "Заменяются ~1500 треков из встроенной базы (патчи метаданных + аудио с зеркал).",
    ),
    AGGRESSIVE(
        "Весь каталог (агрессивный поиск)",
        "База + автоматический поиск незацензуренных версий на YouTube через ретрансляторы для любого трека.",
    ),
}

/** @kotlin.concurrent.Volatile — читается с любого потока (плеер, UI, сеть). */
object FckCensorSettings {
    @kotlin.concurrent.Volatile
    var mode: FckCensorMode = FckCensorMode.FULL
        private set

    /** Агрессивный фолбэк: пробовать внешние источники для ЛЮБОГО трека
     *  (не только помеченного как цензурный). Совпадение при этом только
     *  строгое (название+артист+длительность ±4 с) — цена вопроса качество
     *  до ~256 кбит/с вместо HQ-потока Яндекса. */
    @kotlin.concurrent.Volatile
    var aggressive: Boolean = true

    fun setMode(newMode: FckCensorMode) {
        mode = newMode
    }

    /** Применение пользовательского уровня управления (см. [FckCensorControl]). */
    fun applyControl(control: FckCensorControl) {
        when (control) {
            FckCensorControl.OFF -> {
                mode = FckCensorMode.OFF
                aggressive = false
            }
            FckCensorControl.DATABASE -> {
                mode = FckCensorMode.FULL
                aggressive = false
            }
            FckCensorControl.AGGRESSIVE -> {
                mode = FckCensorMode.FULL
                aggressive = true
            }
        }
    }
}
