package br.com.songplus.companion

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import androidx.test.core.app.ApplicationProvider
import br.com.songplus.companion.databinding.ViewObsidianTopBarBinding
import br.com.songplus.companion.databinding.ViewOceanTopBarBinding
import br.com.songplus.companion.launcher.LauncherActivity
import br.com.songplus.companion.launcher.OfficialHomeManager
import br.com.songplus.companion.overlay.SystemNavBarController
import br.com.songplus.companion.service.CompanionService
import br.com.songplus.companion.ui.HmiNavDestination
import br.com.songplus.companion.ui.HmiNavigator
import br.com.songplus.companion.ui.HmiRoute
import br.com.songplus.companion.ui.HmiShellController
import br.com.songplus.companion.ui.MainActivity
import br.com.songplus.companion.ui.RouteMapActivity
import br.com.songplus.companion.ui.SentryActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class HmiNavigationFlowTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HmiNavigator.resetToRoot()
    }

    @Test
    fun cockpitToMapToSentryToRecordings_backUnwindsStepByStepToCockpit() {
        val cockpit = HmiRoute(HmiNavDestination.COCKPIT)
        val map = HmiRoute(HmiNavDestination.MAP)
        val sentryLive = HmiRoute(HmiNavDestination.SENTRY, recordings = false)
        val sentryRecordings = HmiRoute(HmiNavDestination.SENTRY, recordings = true)

        assertFalse(HmiNavigator.canGoBack(cockpit))
        assertNull(HmiNavigator.peekPrevious(cockpit))

        HmiNavigator.recordCurrent(map)
        HmiNavigator.recordCurrent(sentryLive)
        HmiNavigator.recordCurrent(sentryRecordings)

        assertTrue(HmiNavigator.canGoBack(sentryRecordings))
        assertEquals(sentryLive, HmiNavigator.peekPrevious(sentryRecordings))

        assertEquals(sentryLive, HmiNavigator.popBack(sentryRecordings))
        assertTrue(HmiNavigator.canGoBack(sentryLive))
        assertEquals(map, HmiNavigator.peekPrevious(sentryLive))

        assertEquals(map, HmiNavigator.popBack(sentryLive))
        assertTrue(HmiNavigator.canGoBack(map))
        assertEquals(cockpit, HmiNavigator.peekPrevious(map))

        assertEquals(cockpit, HmiNavigator.popBack(map))
        assertFalse(HmiNavigator.canGoBack(cockpit))
        assertNull(HmiNavigator.peekPrevious(cockpit))
        assertNull(HmiNavigator.popBack(cockpit))
    }

    @Test
    fun cockpitToAutonomy_backReturnsToCockpit() {
        val cockpit = HmiRoute(HmiNavDestination.COCKPIT)
        val autonomy = HmiRoute(HmiNavDestination.MAP, autonomy = true)

        HmiNavigator.recordCurrent(autonomy)
        assertTrue(HmiNavigator.canGoBack(autonomy))
        assertEquals(cockpit, HmiNavigator.peekPrevious(autonomy))
        assertEquals(cockpit, HmiNavigator.popBack(autonomy))
        assertFalse(HmiNavigator.canGoBack(cockpit))
    }

    @Test
    fun cockpitToMapToAutonomy_backReturnsToMapThenCockpit() {
        val cockpit = HmiRoute(HmiNavDestination.COCKPIT)
        val map = HmiRoute(HmiNavDestination.MAP, autonomy = false)
        val autonomy = HmiRoute(HmiNavDestination.MAP, autonomy = true)

        HmiNavigator.recordCurrent(map)
        HmiNavigator.recordCurrent(autonomy)

        assertEquals(map, HmiNavigator.peekPrevious(autonomy))
        assertEquals(map, HmiNavigator.popBack(autonomy))
        assertEquals(cockpit, HmiNavigator.peekPrevious(map))
        assertEquals(cockpit, HmiNavigator.popBack(map))
        assertNull(HmiNavigator.popBack(cockpit))
    }

    @Test
    fun cockpitToMapToClimate_backReturnsToMapThenCockpit() {
        val cockpit = HmiRoute(HmiNavDestination.COCKPIT)
        val map = HmiRoute(HmiNavDestination.MAP)
        val climate = HmiRoute(HmiNavDestination.CLIMATE)

        HmiNavigator.recordCurrent(map)
        HmiNavigator.recordCurrent(climate)

        assertEquals(map, HmiNavigator.peekPrevious(climate))
        assertEquals(map, HmiNavigator.popBack(climate))
        assertEquals(cockpit, HmiNavigator.peekPrevious(map))
        assertEquals(cockpit, HmiNavigator.popBack(map))
        assertNull(HmiNavigator.popBack(cockpit))
    }

    @Test
    fun intentFor_setsExplicitDestinationAndNavigationExtras() {
        val expectedFlags = Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT

        val cockpitIntent = HmiNavigator.intentFor(context, HmiNavDestination.COCKPIT)
        assertEquals(LauncherActivity::class.java.name, cockpitIntent.component?.className)
        assertEquals(expectedFlags, cockpitIntent.flags and expectedFlags)
        assertTrue(cockpitIntent.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false))
        assertFalse(cockpitIntent.getBooleanExtra(CompanionService.EXTRA_OPEN_WIDGETS, false))
        assertFalse(cockpitIntent.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false))

        val widgetsIntent = HmiNavigator.intentFor(context, HmiNavDestination.WIDGETS)
        assertEquals(LauncherActivity::class.java.name, widgetsIntent.component?.className)
        assertTrue(widgetsIntent.getBooleanExtra(CompanionService.EXTRA_OPEN_WIDGETS, false))
        assertFalse(widgetsIntent.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false))

        val climateIntent = HmiNavigator.intentFor(context, HmiNavDestination.CLIMATE)
        assertEquals(LauncherActivity::class.java.name, climateIntent.component?.className)
        assertTrue(climateIntent.getBooleanExtra(CompanionService.EXTRA_OPEN_CLIMATE, false))

        val mapIntent = HmiNavigator.intentFor(context, HmiNavDestination.MAP, autonomy = false)
        assertEquals(RouteMapActivity::class.java.name, mapIntent.component?.className)
        assertTrue(mapIntent.hasExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY))
        assertFalse(mapIntent.getBooleanExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, true))

        val autonomyIntent = HmiNavigator.intentFor(context, HmiNavDestination.MAP, autonomy = true)
        assertEquals(RouteMapActivity::class.java.name, autonomyIntent.component?.className)
        assertTrue(autonomyIntent.hasExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY))
        assertTrue(autonomyIntent.getBooleanExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, false))

        val sentryLiveIntent = HmiNavigator.intentFor(context, HmiNavDestination.SENTRY, recordings = false)
        assertEquals(SentryActivity::class.java.name, sentryLiveIntent.component?.className)
        assertTrue(sentryLiveIntent.hasExtra(HmiNavigator.EXTRA_VIEW_RECORDINGS))
        assertFalse(sentryLiveIntent.getBooleanExtra(HmiNavigator.EXTRA_VIEW_RECORDINGS, true))

        val sentryRecIntent = HmiNavigator.intentFor(context, HmiNavDestination.SENTRY, recordings = true)
        assertEquals(SentryActivity::class.java.name, sentryRecIntent.component?.className)
        assertTrue(sentryRecIntent.hasExtra(HmiNavigator.EXTRA_VIEW_RECORDINGS))
        assertTrue(sentryRecIntent.getBooleanExtra(HmiNavigator.EXTRA_VIEW_RECORDINGS, false))

        val settingsIntent = HmiNavigator.intentFor(
            context,
            HmiNavDestination.SETTINGS,
            openVoice = true,
            isBack = true
        )
        assertEquals(MainActivity::class.java.name, settingsIntent.component?.className)
        assertTrue(settingsIntent.getBooleanExtra(HmiNavigator.EXTRA_OPEN_VOICE, false))
        assertTrue(settingsIntent.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false))
    }

    @Test
    fun navigateAndNavigateBack_dispatchesCrossActivityAndInPlaceTransitions() {
        val hostActivity = Robolectric.buildActivity(Activity::class.java).create().get()
        val shadowHost = shadowOf(hostActivity)

        val cockpit = HmiRoute(HmiNavDestination.COCKPIT)
        val map = HmiRoute(HmiNavDestination.MAP)
        val sentryLive = HmiRoute(HmiNavDestination.SENTRY, recordings = false)
        val sentryRec = HmiRoute(HmiNavDestination.SENTRY, recordings = true)

        // Cockpit -> Map -> Sentry (live) -> Sentry (recordings)
        HmiNavigator.navigate(hostActivity, HmiNavDestination.MAP, fromRoute = cockpit)
        val toMap = shadowHost.nextStartedActivity
        assertEquals(RouteMapActivity::class.java.name, toMap?.component?.className)
        assertFalse(toMap?.getBooleanExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, true) == true)

        HmiNavigator.navigate(hostActivity, HmiNavDestination.SENTRY, recordings = false, fromRoute = map)
        val toSentry = shadowHost.nextStartedActivity
        assertEquals(SentryActivity::class.java.name, toSentry?.component?.className)
        assertFalse(toSentry?.getBooleanExtra(HmiNavigator.EXTRA_VIEW_RECORDINGS, true) == true)

        // In-place switch to Recordings inside SentryActivity
        HmiNavigator.recordCurrent(sentryRec)

        // Back from Recordings -> Sentry (live) handled in-place without launching a new Activity
        var handledInPlaceRoute: HmiRoute? = null
        val firstBackHandled = HmiNavigator.navigateBack(hostActivity, sentryRec) { prev ->
            if (prev.destination == HmiNavDestination.SENTRY) {
                handledInPlaceRoute = prev
                true
            } else {
                false
            }
        }
        assertTrue(firstBackHandled)
        assertEquals(sentryLive, handledInPlaceRoute)
        assertNull(shadowHost.nextStartedActivity)

        // Back from Sentry (live) -> Map launches RouteMapActivity with EXTRA_IS_BACK_NAVIGATION=true
        val secondBackHandled = HmiNavigator.navigateBack(hostActivity, sentryLive) { false }
        assertTrue(secondBackHandled)
        val backToMap = shadowHost.nextStartedActivity
        assertNotNull(backToMap)
        assertEquals(RouteMapActivity::class.java.name, backToMap?.component?.className)
        assertTrue(backToMap?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) == true)
        assertFalse(backToMap?.getBooleanExtra(HmiNavigator.EXTRA_VIEW_AUTONOMY, true) == true)

        // Back from Map -> Cockpit launches LauncherActivity with EXTRA_OPEN_COCKPIT=true
        val thirdBackHandled = HmiNavigator.navigateBack(hostActivity, map)
        assertTrue(thirdBackHandled)
        val backToCockpit = shadowHost.nextStartedActivity
        assertNotNull(backToCockpit)
        assertEquals(LauncherActivity::class.java.name, backToCockpit?.component?.className)
        assertTrue(backToCockpit?.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false) == true)
        assertTrue(backToCockpit?.getBooleanExtra(HmiNavigator.EXTRA_IS_BACK_NAVIGATION, false) == true)

        // Back on Cockpit root returns false and launches nothing
        assertFalse(HmiNavigator.navigateBack(hostActivity, cockpit))
        assertNull(shadowHost.nextStartedActivity)
    }

    @Test
    fun navigateToCockpit_resetsHistoryStackToRoot() {
        val hostActivity = Robolectric.buildActivity(Activity::class.java).create().get()
        val shadowHost = shadowOf(hostActivity)

        HmiNavigator.recordCurrent(HmiRoute(HmiNavDestination.WIDGETS))
        HmiNavigator.recordCurrent(HmiRoute(HmiNavDestination.MAP))
        HmiNavigator.recordCurrent(HmiRoute(HmiNavDestination.SETTINGS))

        HmiNavigator.navigate(hostActivity, HmiNavDestination.COCKPIT)
        val started = shadowHost.nextStartedActivity
        assertEquals(LauncherActivity::class.java.name, started?.component?.className)
        assertTrue(started?.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false) == true)

        assertFalse(HmiNavigator.canGoBack(HmiRoute(HmiNavDestination.COCKPIT)))
        assertNull(HmiNavigator.popBack(HmiRoute(HmiNavDestination.COCKPIT)))
    }

    @Test
    fun historyStack_boundsToTwentyEntriesWhilePreservingCockpitAnchor() {
        val sequence = listOf(
            HmiRoute(HmiNavDestination.WIDGETS),
            HmiRoute(HmiNavDestination.CLIMATE),
            HmiRoute(HmiNavDestination.MAP, autonomy = false),
            HmiRoute(HmiNavDestination.MAP, autonomy = true),
            HmiRoute(HmiNavDestination.SENTRY, recordings = false),
            HmiRoute(HmiNavDestination.SENTRY, recordings = true),
            HmiRoute(HmiNavDestination.SETTINGS)
        )
        // Push 28 distinct consecutive transitions
        repeat(4) {
            sequence.forEach { HmiNavigator.recordCurrent(it) }
        }

        // Unwinding from the top should never exceed 19 back hops (20 total entries including Cockpit root)
        var current = sequence.last()
        var hops = 0
        while (true) {
            val prev = HmiNavigator.popBack(current) ?: break
            hops++
            current = prev
            assertTrue("History stack exceeded 20 entries", hops <= 20)
        }
        assertEquals(19, hops)
        assertEquals(HmiRoute(HmiNavDestination.COCKPIT), current)
    }

    @Test
    fun homeIntents_setOpenCockpitExtraAndPerformHomeResetsHistory() {
        val officialIntent = OfficialHomeManager.createLaunchCockpitIntent(context)
        assertEquals(LauncherActivity::class.java.name, officialIntent.component?.className)
        assertTrue(officialIntent.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false))

        HmiNavigator.recordCurrent(HmiRoute(HmiNavDestination.MAP))
        HmiNavigator.recordCurrent(HmiRoute(HmiNavDestination.SENTRY, recordings = true))
        assertTrue(HmiNavigator.canGoBack(HmiRoute(HmiNavDestination.SENTRY, recordings = true)))

        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = shadowOf(app)
        while (shadowApp.nextStartedActivity != null) Unit

        SystemNavBarController.performHome(app)
        val homeIntent = shadowApp.nextStartedActivity
        assertNotNull(homeIntent)
        assertEquals(LauncherActivity::class.java.name, homeIntent?.component?.className)
        assertTrue(homeIntent?.getBooleanExtra(HmiNavigator.EXTRA_OPEN_COCKPIT, false) == true)
        assertFalse(HmiNavigator.canGoBack(HmiRoute(HmiNavDestination.COCKPIT)))
    }

    @Test
    fun canonicalTopBars_bindBackButtonVisibilityAndClickCallback() {
        val themedCtx = ContextThemeWrapper(context, R.style.Theme_SongPlusCompanion)
        val inflater = LayoutInflater.from(themedCtx)
        val noopNav = HmiShellController.NavCallbacks(
            onCockpit = {},
            onWidgets = {},
            onClimate = {},
            onMap = {},
            onSentry = {},
            onSettings = {}
        )

        val oceanTopBar = ViewOceanTopBarBinding.inflate(inflater)
        HmiShellController.bindOceanTopBar(oceanTopBar, HmiShellController.TopBarCallbacks(nav = noopNav))
        assertEquals(View.GONE, oceanTopBar.btnOceanNavBack.visibility)

        var oceanBackClicks = 0
        HmiShellController.bindOceanTopBar(
            oceanTopBar,
            HmiShellController.TopBarCallbacks(nav = noopNav, onBackClick = { oceanBackClicks++ })
        )
        assertEquals(View.VISIBLE, oceanTopBar.btnOceanNavBack.visibility)
        oceanTopBar.btnOceanNavBack.performClick()
        assertEquals(1, oceanBackClicks)
        HmiShellController.setOceanBackVisible(oceanTopBar, false)
        assertEquals(View.GONE, oceanTopBar.btnOceanNavBack.visibility)
        HmiShellController.setOceanBackVisible(oceanTopBar, true)
        assertEquals(View.VISIBLE, oceanTopBar.btnOceanNavBack.visibility)

        val obsidianTopBar = ViewObsidianTopBarBinding.inflate(inflater)
        HmiShellController.bindObsidianTopBar(
            themedCtx,
            obsidianTopBar,
            HmiShellController.TopBarCallbacks(nav = noopNav)
        )
        assertEquals(View.GONE, obsidianTopBar.btnObsidianNavBack.visibility)

        var obsidianBackClicks = 0
        HmiShellController.bindObsidianTopBar(
            themedCtx,
            obsidianTopBar,
            HmiShellController.TopBarCallbacks(nav = noopNav, onBackClick = { obsidianBackClicks++ })
        )
        assertEquals(View.VISIBLE, obsidianTopBar.btnObsidianNavBack.visibility)
        obsidianTopBar.btnObsidianNavBack.performClick()
        assertEquals(1, obsidianBackClicks)
        HmiShellController.setObsidianBackVisible(obsidianTopBar, false)
        assertEquals(View.GONE, obsidianTopBar.btnObsidianNavBack.visibility)
        HmiShellController.setObsidianBackVisible(obsidianTopBar, true)
        assertEquals(View.VISIBLE, obsidianTopBar.btnObsidianNavBack.visibility)
    }
}
