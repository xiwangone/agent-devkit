package ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Desktop UI copy backed by the seven bundled locale resources. */
object UiLocalization {
    data class LanguageOption(val preference: String, val labelKey: String)

    val languageOptions: List<LanguageOption> = listOf(
        LanguageOption("system", "跟随系统"),
        LanguageOption("en", "English"),
        LanguageOption("zh-CN", "简体中文"),
        LanguageOption("zh-TW", "繁體中文"),
        LanguageOption("ja", "日本語"),
        LanguageOption("ko", "한국어"),
        LanguageOption("ru", "Русский"),
        LanguageOption("ar", "العربية"),
    )

    private val preferenceState = mutableStateOf("system")
    private val bundles = ConcurrentHashMap<String, Map<String, String>>()
    private val numberedPlaceholder = Regex("\\{(\\d+)}")

    val preference: String
        get() = preferenceState.value

    fun isSupportedPreference(value: String): Boolean =
        value == "system" || languageOptions.any { it.preference == value }

    fun setPreference(value: String) {
        preferenceState.value = value.takeIf(::isSupportedPreference) ?: "system"
    }

    fun text(source: String): String {
        val active = activeLocaleTag()
        return resource(active)[source] ?: resource("en")[source] ?: source
    }

    fun format(template: String, vararg values: Any?): String =
        numberedPlaceholder.replace(text(template)) { match ->
            val index = match.groupValues[1].toIntOrNull()
            if (index == null || index !in values.indices) match.value
            else values[index]?.toString().orEmpty()
        }

    fun localeTag(): String = activeLocaleTag()

    fun layoutDirection(): LayoutDirection =
        if (activeLocaleTag() == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr

    private fun activeLocaleTag(): String {
        val selected = preferenceState.value
        if (selected != "system") return selected
        val system = Locale.getDefault()
        return when (system.language.lowercase(Locale.ROOT)) {
            "zh" -> if (
                system.script.equals("Hant", ignoreCase = true) ||
                system.country.uppercase(Locale.ROOT) in setOf("TW", "HK", "MO")
            ) "zh-TW" else "zh-CN"
            "en", "ja", "ko", "ru", "ar" -> system.language.lowercase(Locale.ROOT)
            else -> "en"
        }
    }

    private fun resource(locale: String): Map<String, String> = bundles.computeIfAbsent(locale) {
        val stream = UiLocalization::class.java.classLoader
            .getResourceAsStream("ui/strings_$locale.json") ?: return@computeIfAbsent emptyMap()
        stream.bufferedReader(Charsets.UTF_8).use { reader ->
            Json.parseToJsonElement(reader.readText()).jsonObject.mapValues { (_, value) ->
                value.jsonPrimitive.contentOrNull.orEmpty()
            }
        }
    }
}

fun uiText(source: String): String = UiLocalization.text(source)

fun uiTextFormat(template: String, vararg values: Any?): String =
    UiLocalization.format(template, *values)
