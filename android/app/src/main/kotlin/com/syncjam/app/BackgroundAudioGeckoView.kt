package com.syncjam.app

import android.content.Context
import android.util.AttributeSet
import android.view.View
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoView

/**
 * GeckoView subclass that preserves active priority during background/screen-off jam sessions
 * and reinforces session wakefulness after Android tears down window surfaces on screen off.
 */
class BackgroundAudioGeckoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : GeckoView(context, attrs) {

    @Volatile
    var keepAliveInBackground: Boolean = false

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepAliveInBackground && (visibility == View.GONE || visibility == View.INVISIBLE)) {
            super.onWindowVisibilityChanged(View.VISIBLE)
            session?.setActive(true)
            session?.setPriorityHint(GeckoSession.PRIORITY_HIGH)
            SyncJamGeckoEngine.reinforceBackgroundPlayback()
        } else {
            super.onWindowVisibilityChanged(visibility)
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        if (keepAliveInBackground && (visibility == View.GONE || visibility == View.INVISIBLE)) {
            super.onVisibilityChanged(changedView, View.VISIBLE)
            SyncJamGeckoEngine.reinforceBackgroundPlayback()
        } else {
            super.onVisibilityChanged(changedView, visibility)
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (keepAliveInBackground) {
            SyncJamGeckoEngine.reinforceBackgroundPlayback()
        }
    }
}
