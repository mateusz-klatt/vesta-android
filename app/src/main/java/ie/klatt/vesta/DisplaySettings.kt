package ie.klatt.vesta

import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import androidx.annotation.StringRes
import org.xmlpull.v1.XmlPullParser
import java.util.Locale

internal enum class TemperatureScale(@StringRes val title: Int) {
    Celsius(R.string.display_settings_celsius),
    Fahrenheit(R.string.display_settings_fahrenheit),
}

internal class DisplaySettings(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("display_settings", Context.MODE_PRIVATE)
    private val localeManager = app.getSystemService(LocaleManager::class.java)

    val languages: List<Locale> = buildList {
        app.resources.getXml(R.xml.locales_config).use { config ->
            var event = config.next()
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && config.name == "locale") {
                    val tag = config.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
                    add(Locale.forLanguageTag(checkNotNull(tag)))
                }
                event = config.next()
            }
        }
    }

    var temperature: TemperatureScale
        get() = if (preferences.getBoolean("fahrenheit", false)) TemperatureScale.Fahrenheit else TemperatureScale.Celsius
        set(value) {
            preferences.edit().putBoolean("fahrenheit", value == TemperatureScale.Fahrenheit).apply()
        }

    var language: Locale?
        get() = localeManager.applicationLocales[0]
        set(value) {
            localeManager.applicationLocales = if (value == null) LocaleList.getEmptyLocaleList() else LocaleList(value)
        }
}

internal fun Locale.autonym(): String = getDisplayName(this).replaceFirstChar { it.titlecase(this) }
