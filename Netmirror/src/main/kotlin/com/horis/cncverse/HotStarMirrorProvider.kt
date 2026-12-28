package com.horis.cncverse

import android.content.Context

class HotStarMirrorProvider : WebMirrorBaseProvider(
    name = "Hotstar"
) {
    override fun homeTitle(): String = "Hotstar"

    companion object {
        var context: Context? = null
    }
}
