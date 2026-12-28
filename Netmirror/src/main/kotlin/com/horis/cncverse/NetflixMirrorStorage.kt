package com.horis.cncverse

import android.content.Context
import android.content.SharedPreferences

object NetflixMirrorStorage {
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

    fun getWebCookie(): String? = prefs.getString("web_cookie", null)

    fun getWebCookieTimestamp(): Long = prefs.getLong("web_cookie_ts", 0L)

    fun clearWebCookie() {
        prefs.edit().remove("web_cookie").remove("web_cookie_ts").apply()
    }

    /** True when the stored cookie carries the login pair needed by post.php / play.php. */
    fun hasLoginCookies(): Boolean {
        val c = getWebCookie() ?: return false
        return c.contains("t_hash_p=") && c.contains("user_token=")
    }
}
