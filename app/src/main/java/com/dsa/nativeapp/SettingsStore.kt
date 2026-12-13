package com.dsa.nativeapp

import android.content.Context

/**
 * GitHub 연동 설정 저장소.
 * 토큰은 앱 전용 SharedPreferences에 저장됩니다.
 */
class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("dsa_settings", Context.MODE_PRIVATE)

    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(value) {
            prefs.edit().putString("token", value.trim()).apply()
        }

    var owner: String
        get() = prefs.getString("owner", "") ?: ""
        set(value) {
            prefs.edit().putString("owner", value.trim()).apply()
        }

    var repo: String
        get() = prefs.getString("repo", "") ?: ""
        set(value) {
            prefs.edit().putString("repo", value.trim()).apply()
        }

    var branch: String
        get() = prefs.getString("branch", "main")?.ifBlank { "main" } ?: "main"
        set(value) {
            prefs.edit().putString("branch", value.trim().ifBlank { "main" }).apply()
        }

    fun isReady(): Boolean {
        return token.isNotBlank() && owner.isNotBlank() && repo.isNotBlank()
    }

    fun repoLabel(): String {
        return if (owner.isNotBlank() && repo.isNotBlank()) "$owner/$repo" else "저장소 미설정"
    }
}
