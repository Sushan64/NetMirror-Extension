package com.horis.cncverse

import android.content.Context

class NetflixMirrorProvider : WebMirrorBaseProvider(
    name = "Netflix"
) {
    override fun homeTitle(): String = "Netflix"

    companion object {
        var context: Context? = null
    }
}
