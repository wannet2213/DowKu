package id.dowku

import android.content.Context
import android.content.res.Configuration

internal enum class ThemeMode(val label: Int, val nightMode: Int? = null) {
    SYSTEM(R.string.theme_system),
    LIGHT(R.string.theme_light, Configuration.UI_MODE_NIGHT_NO),
    DARK(R.string.theme_dark, Configuration.UI_MODE_NIGHT_YES);

    fun save(context: Context) {
        preferences(context).edit().putString("mode", name).apply()
    }

    companion object {
        fun load(context: Context): ThemeMode {
            val stored = preferences(context).getString("mode", null)
            return entries.firstOrNull { it.name == stored } ?: SYSTEM
        }

        private fun preferences(context: Context) = context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
    }
}
