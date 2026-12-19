package com.vtuli8709.nookstead.mobile

import android.content.Context

/**
 * One [NooksteadAppState] per process, shared by the UI and the browser
 * bridge service so both see the same library.
 */
object NooksteadState {
    @Volatile
    private var instance: NooksteadAppState? = null

    fun get(context: Context): NooksteadAppState =
        instance ?: synchronized(this) {
            instance ?: NooksteadAppState(context.applicationContext).also { instance = it }
        }
}
