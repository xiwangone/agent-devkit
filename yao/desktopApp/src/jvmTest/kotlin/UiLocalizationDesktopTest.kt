import androidx.compose.ui.unit.LayoutDirection
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import ui.UiLocalization
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UiLocalizationDesktopTest {
    private val locales = listOf("en", "zh-CN", "zh-TW", "ja", "ko", "ru", "ar")
    private val placeholders = Regex("\\{\\d+}")

    @Test
    fun sevenLocaleResourcesHaveTheSameKeysAndPlaceholders() {
        var expectedKeys: Set<String>? = null
        for (locale in locales) {
            val stream = javaClass.classLoader.getResourceAsStream("ui/strings_$locale.json")
            assertNotNull(stream, "缺少 locale 资源：$locale")
            val json = stream.bufferedReader(Charsets.UTF_8).use {
                Json.parseToJsonElement(it.readText()).jsonObject
            }
            val keys = json.keys
            if (expectedKeys == null) expectedKeys = keys else assertEquals(expectedKeys, keys, "locale=$locale")
            for ((source, value) in json) {
                val translated = value.jsonPrimitive.contentOrNull.orEmpty()
                assertEquals(
                    placeholders.findAll(source).map { it.value }.toList(),
                    placeholders.findAll(translated).map { it.value }.toList(),
                    "placeholder mismatch locale=$locale source=$source translated=$translated",
                )
                if (source.isNotBlank()) assertTrue(translated.isNotBlank(), "empty translation locale=$locale source=$source")
            }
        }
        assertFalse(expectedKeys.isNullOrEmpty())
    }

    @Test
    fun localePreferenceChangesCopyAndArabicDirection() {
        try {
            UiLocalization.setPreference("en")
            assertEquals("Interface language", UiLocalization.text("界面语言"))
            assertEquals("Size 12", UiLocalization.format("Size {0}", 12))
            UiLocalization.setPreference("zh-TW")
            assertEquals("介面語言", UiLocalization.text("界面语言"))
            UiLocalization.setPreference("ar")
            assertEquals(LayoutDirection.Rtl, UiLocalization.layoutDirection())
            assertEquals(LayoutDirection.Ltr, UiLocalization.run {
                setPreference("en")
                layoutDirection()
            })
        } finally {
            UiLocalization.setPreference("system")
        }
    }

    @Test
    fun oldSettingsWithoutLocaleUseSystemAndInvalidLocaleIsSanitized() {
        val dir = Files.createTempDirectory("yao-locale-settings")
        val file = dir.resolve("settings.json")
        Files.writeString(file, """{"baseUrl":"https://example.com","modelId":"old-model"}""")
        val loaded = YaoSettingsStore(file).load()
        assertEquals("system", loaded.uiLanguage)
        assertEquals("system", YaoSettings(uiLanguage = "fr").validated().uiLanguage)
        dir.toFile().deleteRecursively()
    }
}
