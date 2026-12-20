package org.fcitx.fcitx5.android.ui.main.settings.behavior

import androidx.annotation.StringRes
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.prefs.AppPrefs
import org.fcitx.fcitx5.android.data.prefs.ManagedPreferenceFragment

class EngineSettingsFragment : ManagedPreferenceFragment(AppPrefs.getInstance().engine) {

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        val eng = AppPrefs.getInstance().engine

        val byKey = LinkedHashMap<String, Preference>()
        for (i in 0 until screen.preferenceCount) {
            val p = screen.getPreference(i)
            byKey[p.key ?: "anon_$i"] = p
        }
        screen.removeAll()

        fun addGroup(@StringRes titleRes: Int, keys: List<String>) {
            val picked = keys.mapNotNull { byKey.remove(it) }
            if (picked.isEmpty()) return
            val cat = PreferenceCategory(ctx).apply {
                setTitle(titleRes)
                isIconSpaceReserved = false
            }
            screen.addPreference(cat)
            picked.forEachIndexed { idx, pref ->
                pref.order = idx
                cat.addPreference(pref)
            }
        }

        addGroup(
            R.string.engine_group_general,
            listOf(
                eng.shuangpinScheme.key,
                eng.traditionalEnabled.key,
                eng.traditionalVariant.key,
                eng.simplifiedVariant.key,
                eng.enablePrediction.key,
                eng.enableT9MixedEnglish.key,
                eng.enableEnglishCompletion.key,
                eng.enableLearning.key
            )
        )

        addGroup(
            R.string.fuzzy_pinyin_category,
            listOf(
                eng.fuzzyZZh.key,
                eng.fuzzyCCh.key,
                eng.fuzzySSh.key,
                eng.fuzzyNL.key,
                eng.fuzzyFH.key,
                eng.fuzzyRL.key,
                eng.fuzzyAnAng.key,
                eng.fuzzyEnEng.key,
                eng.fuzzyInIng.key,
                eng.fuzzyIanIang.key,
                eng.fuzzyUanUang.key,
                eng.fuzzyUOu.key,
                eng.fuzzyVeUe.key,
                eng.fuzzyVU.key
            )
        )

        if (byKey.isNotEmpty()) {
            val rest = PreferenceCategory(ctx).apply {
                setTitle(R.string.settings_cat_other)
                isIconSpaceReserved = false
            }
            screen.addPreference(rest)
            byKey.values.forEachIndexed { idx, pref ->
                pref.order = idx
                rest.addPreference(pref)
            }
        }
    }
}
