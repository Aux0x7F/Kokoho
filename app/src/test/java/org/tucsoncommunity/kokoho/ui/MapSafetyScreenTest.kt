package org.tucsoncommunity.kokoho.ui

import android.app.Application
import android.content.Context
import android.content.DialogInterface
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import org.tucsoncommunity.kokoho.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** What the main screen says when the map closed the app while starting. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class MapSafetyScreenTest {
    private lateinit var ctx: Context

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        org.tucsoncommunity.kokoho.storage.KokohoPrefsStore.settings(ctx).edit().clear().commit()
        MapSafety.live = false
        Prefs.setViewPanes(ctx, setOf("map", "list"))
    }

    private fun titleOf(d: AlertDialog) = d.findViewById<android.widget.TextView>(androidx.appcompat.R.id.alertTitle)!!.text.toString()

    @Test
    fun theMainScreenJustSaysSo() {
        val activity = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).create().get()
        activity.setTheme(org.tucsoncommunity.kokoho.R.style.Theme_Kokoho)
        MapSafetyUi.tell(activity, MapSafety.Recovery.MAP_OFF)
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertEquals(MapSafetyUi.OFF_TITLE, titleOf(dialog))
        assertEquals("OK", dialog.getButton(DialogInterface.BUTTON_POSITIVE).text.toString())
        assertFalse("nothing to try again from here", dialog.getButton(DialogInterface.BUTTON_NEGATIVE).visibility == android.view.View.VISIBLE)
    }

    @Test
    fun theOpenGlRetryIsATextNoteNotADialog() {
        val activity = Robolectric.buildActivity(androidx.appcompat.app.AppCompatActivity::class.java).create().get()
        activity.setTheme(org.tucsoncommunity.kokoho.R.style.Theme_Kokoho)
        var started = 0
        MapSafetyUi.tell(activity, MapSafety.Recovery.OPENGL, onTryAgain = { started++ })
        assertEquals("the map starts right away", 1, started)
        assertEquals(MapSafetyUi.OPENGL_NOTE, org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }
}
