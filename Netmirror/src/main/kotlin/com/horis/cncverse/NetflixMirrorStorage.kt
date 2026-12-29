package com.horis.cncverse

import android.content.Context
import android.content.SharedPreferences
import java.io.File

object NetflixMirrorStorage {
    private const val IMPORT_FILE = "netmirror_cookie.txt"
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        this.context = context.applicationContext
        this.prefs = context.getSharedPreferences("NetflixMirrorPrefs", Context.MODE_PRIVATE)
    }

    // ---- legacy NewTV cookie (kept for rollback) ----
    fun saveCookie(cookie: String) {
        val editor = prefs.edit()
        editor.putString("nf_cookie", cookie)
        editor.putLong("nf_cookie_timestamp", System.currentTimeMillis())
        editor.apply()
    }

    fun getCookie(): Pair<String?, Long> {
        return Pair(
            prefs.getString("nf_cookie", null),
            prefs.getLong("nf_cookie_timestamp", 0L)
        )
    }

    fun clearCookie() {
        val editor = prefs.edit()
        editor.remove("nf_cookie")
        editor.remove("nf_cookie_timestamp")
        editor.apply()
    }

    // ---- web-version session (net11.cc) ----
    // Raw Cookie header value captured from the login WebView, e.g.
    // "t_hash_p=...; user_token=...; t_hash=..."
    fun saveWebCookie(cookie: String) {
        prefs.edit().putString("web_cookie", cookie)
            .putLong("web_cookie_ts", System.currentTimeMillis())
            .apply()
    }

    fun getWebCookie(): String? {
        val stored = prefs.getString("web_cookie", null)
        if (isLoginCookie(stored)) return stored
        // Side-load fallback (v49): if the in-app WebView cannot get past the
        // net11.cc browser check on a TV, a signed-in browser's Cookie header can be
        // dropped into Android/data/com.lagradost.cloudstream3/files/netmirror_cookie.txt.
        val imported = readImportedCookie()
        if (imported != null) {
            saveWebCookie(imported)
            return imported
        }
        return stored
    }

    fun getWebCookieTimestamp(): Long = prefs.getLong("web_cookie_ts", 0L)

    // ---- cached display metadata for web-home cards (post.php?id=...) ----
    fun getHomeTitle(id: String): String? =
        prefs.getString("home_title_$id", null)?.takeIf { it.isNotBlank() }

    fun saveHomeTitles(titles: Map<String, String>) {
        if (titles.isEmpty()) return
        val editor = prefs.edit()
        titles.forEach { (id, title) ->
            if (id.isNotBlank() && title.isNotBlank()) editor.putString("home_title_$id", title)
        }
        editor.apply()
    }

    /** JSON metadata {title, type, year, match} for a web-home card. */
    fun getHomeMeta(id: String): String? =
        prefs.getString("home_meta_$id", null)?.takeIf { it.isNotBlank() }

    fun saveHomeMetas(metas: Map<String, String>) {
        if (metas.isEmpty()) return
        val editor = prefs.edit()
        metas.forEach { (id, json) ->
            if (id.isNotBlank() && json.isNotBlank()) editor.putString("home_meta_$id", json)
        }
        editor.apply()
    }

    // ---- provider-driven hero artwork (billboard) ----
    fun saveHeroArt(id: String, backdrop: String?, logo: String?) {
        if (id.isBlank()) return
        val editor = prefs.edit()
        if (!backdrop.isNullOrBlank()) editor.putString("hero_bg_$id", backdrop)
        if (!logo.isNullOrBlank()) editor.putString("hero_logo_$id", logo)
        editor.apply()
    }

    fun getHeroBackdrop(id: String): String? =
        prefs.getString("hero_bg_$id", null)?.takeIf { it.isNotBlank() }

    fun getHeroLogo(id: String): String? =
        prefs.getString("hero_logo_$id", null)?.takeIf { it.isNotBlank() }

    fun clearWebCookie() {
        prefs.edit().remove("web_cookie").remove("web_cookie_ts").apply()
    }

    private fun isLoginCookie(c: String?): Boolean =
        c != null && c.contains("t_hash_p=") && c.contains("user_token=")

    private fun readImportedCookie(): String? {
        return try {
            val dir = context.getExternalFilesDir(null) ?: return null
            val file = File(dir, IMPORT_FILE)
            if (!file.isFile) return null
            var text = file.readText().trim()
            if (text.startsWith("Cookie:", ignoreCase = true)) text = text.substring(7).trim()
            text = text.lines().firstOrNull()?.trim().orEmpty()
            if (!isLoginCookie(text)) return null
            runCatching { file.delete() }
            text
        } catch (_: Throwable) {
            null
        }
    }

    /** True when the stored cookie carries the login pair needed by post.php / play.php. */
    fun hasLoginCookies(): Boolean = isLoginCookie(getWebCookie())
}
