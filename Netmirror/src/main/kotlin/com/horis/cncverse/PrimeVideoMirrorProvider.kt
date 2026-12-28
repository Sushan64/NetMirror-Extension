package com.horis.cncverse

import android.content.Context

class PrimeVideoMirrorProvider : WebMirrorBaseProvider(
    name = "Prime Video"
) {
    override fun homeTitle(): String = "Prime Video"

    companion object {
        var context: Context? = null
    }
}
