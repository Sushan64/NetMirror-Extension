package com.horis.cncverse

import android.content.Context

class DisneyPlusProvider : WebMirrorBaseProvider(
    name = "Disney Plus"
) {
    override fun homeTitle(): String = "Disney+"

    companion object {
        var context: Context? = null
    }
}
