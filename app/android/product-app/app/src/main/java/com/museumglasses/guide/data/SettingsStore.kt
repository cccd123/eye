package com.museumglasses.guide.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.museumglasses.guide.BuildConfig
import com.museumglasses.guide.glasses.ApCredentials
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.SecureRandom
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "settings")

data class Settings(
    val backendUrl: String,
    val persona: String,
    val sessionId: String,
    val onboardingDone: Boolean,
    val glassesMac: String?,
    val glassesName: String?,
    val legacyHotspot: Boolean,
)

/**
 * 本机设置。热点密码只存在本应用私有存储中，不写日志、不上传。
 * （未使用 Keystore 加密：DataStore 文件位于应用私有目录、allowBackup=false；
 *  若需要更高等级保护，可替换为 EncryptedSharedPreferences。）
 */
class SettingsStore(private val context: Context) {

    private object K {
        val backendUrl = stringPreferencesKey("backend_url")
        val persona = stringPreferencesKey("persona")
        val sessionId = stringPreferencesKey("session_id")
        val onboarding = booleanPreferencesKey("onboarding_done")
        val mac = stringPreferencesKey("glasses_mac")
        val name = stringPreferencesKey("glasses_name")
        val apSsid = stringPreferencesKey("ap_ssid")
        val apPwd = stringPreferencesKey("ap_pwd")
        val legacy = booleanPreferencesKey("legacy_hotspot")
    }

    val settings: Flow<Settings> = context.dataStore.data.map { it.toSettings() }

    suspend fun current(): Settings {
        val s = settings.first()
        if (s.sessionId.isEmpty()) return s.copy(sessionId = newSession())
        return s
    }

    private fun Preferences.toSettings() = Settings(
        backendUrl = if (BuildConfig.BACKEND_EDITABLE) this[K.backendUrl] ?: BuildConfig.DEFAULT_BACKEND_URL
        else BuildConfig.DEFAULT_BACKEND_URL,
        persona = this[K.persona] ?: "expert",
        sessionId = this[K.sessionId] ?: "",
        onboardingDone = this[K.onboarding] ?: false,
        glassesMac = this[K.mac],
        glassesName = this[K.name],
        legacyHotspot = this[K.legacy] ?: false,
    )

    suspend fun setBackendUrl(url: String) = context.dataStore.edit { it[K.backendUrl] = url.trim().trimEnd('/') }
    suspend fun setPersona(key: String) = context.dataStore.edit { it[K.persona] = key }
    suspend fun setOnboardingDone() = context.dataStore.edit { it[K.onboarding] = true }
    suspend fun setLegacyHotspot(on: Boolean) = context.dataStore.edit { it[K.legacy] = on }

    suspend fun rememberGlasses(mac: String, name: String) = context.dataStore.edit {
        if (it[K.mac] != mac) {
            // 换了一副眼镜：重新生成热点账号
            it.remove(K.apSsid)
            it.remove(K.apPwd)
        }
        it[K.mac] = mac
        it[K.name] = name
    }

    suspend fun forgetGlasses() = context.dataStore.edit {
        it.remove(K.mac); it.remove(K.name); it.remove(K.apSsid); it.remove(K.apPwd)
    }

    /** 开始一次新的参观：换一个 session_id，后端的追问上下文随之隔离。 */
    suspend fun newSession(): String {
        val id = "app-" + UUID.randomUUID().toString()
        context.dataStore.edit { it[K.sessionId] = id }
        return id
    }

    /** 每副眼镜一套独立热点账号；兼容模式下使用已真机验证的 AIAP / 12345678。 */
    suspend fun hotspotCredentials(): ApCredentials {
        val prefs = context.dataStore.data.first()
        if (prefs[K.legacy] == true) return ApCredentials.LEGACY
        val ssid = prefs[K.apSsid]
        val pwd = prefs[K.apPwd]
        if (!ssid.isNullOrEmpty() && !pwd.isNullOrEmpty()) return ApCredentials(ssid, pwd)
        val generated = ApCredentials.generate(SecureRandom())
        context.dataStore.edit {
            it[K.apSsid] = generated.ssid
            it[K.apPwd] = generated.password
        }
        return generated
    }
}
