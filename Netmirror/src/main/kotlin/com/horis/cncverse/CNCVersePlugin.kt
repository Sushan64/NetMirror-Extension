package com.horis.cncverse

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import android.content.Context

@CloudstreamPlugin
open class CNCVersePlugin : Plugin() {

    override fun load(context: Context) {
        // All providers should be added in this manner. Please don't edit the providers list directly.
        NetflixMirrorStorage.init(context.applicationContext)
        registerMainAPI(NetflixMirrorProvider())
        registerMainAPI(PrimeVideoMirrorProvider())
        registerMainAPI(HotStarMirrorProvider())
        registerMainAPI(DisneyPlusProvider())
    }

    companion object {
        @Volatile
        private var loginDialogShowing = false

        /**
         * Opens net11.cc in a WebView dialog. After the user signs in (Google/OTP),
         * the session cookies (t_hash_p, user_token, t_hash) are captured and stored.
         * Blocking `isLogin` waits for capture completion when called from a suspend context helper.
         */
        fun openLogin(activity: Activity?) {
            val ctx = activity ?: CommonActivity.activity ?: return
            if (loginDialogShowing) return
            loginDialogShowing = true
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val dialog = Dialog(ctx)
                dialog.setOnDismissListener { loginDialogShowing = false }
                val layout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                val web = WebView(ctx)
                layout.addView(
                    web,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        (ctx.resources.displayMetrics.heightPixels * 0.85f).toInt()
                    )
                )
                dialog.setContentView(layout)
                dialog.show()

                val cookieMgr = CookieManager.getInstance()
                cookieMgr.setAcceptCookie(true)
                cookieMgr.setAcceptThirdPartyCookies(web, true)
                web.settings.javaScriptEnabled = true
                web.settings.domStorageEnabled = true
                web.settings.userAgentString =
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/147.0.0.0 Mobile Safari/537.36"

                var lastUrl: String? = null
                web.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        val u = url ?: return
                        if (u.contains("net11.cc") || u.contains("net90.cc")) {
                            val raw = cookieMgr.getCookie("https://net11.cc/") ?: return
                            if (raw.contains("t_hash_p=") && raw.contains("user_token=")) {
                                // found the login pair — persist minimal cookie set
                                val keep = raw.split("; ")
                                    .filter { it.startsWith("t_hash_p=") || it.startsWith("user_token=") || it.startsWith("t_hash=") }
                                    .joinToString("; ")
                                if (keep.isNotBlank()) {
                                    NetflixMirrorStorage.saveWebCookie(keep)
                                    lastUrl = u
                                    Handler(Looper.getMainLooper()).postDelayed({ dialog.dismiss() }, 1200)
                                }
                            }
                        }
                    }
                }
                web.loadUrl("https://net11.cc/home")
            }
        }
    }
}
