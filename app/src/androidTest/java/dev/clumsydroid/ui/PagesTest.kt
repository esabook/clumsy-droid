package dev.clumsydroid.ui

import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.clumsydroid.Settings
import dev.clumsydroid.impair.Capture
import dev.clumsydroid.impair.ClumsyConfig
import dev.clumsydroid.impair.Fn
import dev.clumsydroid.impair.NetProfiles
import dev.clumsydroid.impair.SavedProfiles
import dev.clumsydroid.impair.SavedScenarios
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * The pages and the rack, driven like a user would. Runs on a device or emulator; the app's
 * saved settings are backed up before each test and put back after it.
 */
@RunWith(AndroidJUnit4::class)
class PagesTest {
    @get:Rule
    val rule = createComposeRule()

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs get() = context.getSharedPreferences("clumsy", Context.MODE_PRIVATE)
    private lateinit var backup: Map<String, *>
    private val testFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        Settings.load(context)
        backup = prefs.all.toMap()
        SavedProfiles.set(emptyList())
        SavedScenarios.set(emptyList())
    }

    @After
    fun tearDown() {
        prefs.edit().clear().apply {
            for ((k, v) in backup) when (v) {
                is String -> putString(k, v)
                is Boolean -> putBoolean(k, v)
                is Int -> putInt(k, v)
                is Long -> putLong(k, v)
                is Float -> putFloat(k, v)
            }
        }.commit()
        testFiles.forEach { it.delete() }
    }

    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) =
        rule.setContent { ClumsyTheme { content() } }

    @Test
    fun networkPresetAppliesAndGoesBack() {
        var cfg by mutableStateOf(ClumsyConfig().copy(filter = "udp"))
        var back = false
        show { NetworkPage(cfg, { cfg = it }, { back = true }) }
        rule.onNodeWithText("3G").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("3g", NetProfiles.match(cfg)?.key)
        assertEquals("udp", cfg.filter)
        assertTrue(back)
    }

    @Test
    fun ipv4OnlyToggles() {
        var cfg by mutableStateOf(ClumsyConfig())
        show { NetworkPage(cfg, { cfg = it }, {}) }
        rule.onNodeWithText("IPv4 only").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(cfg.ipv4Only)
        rule.onNodeWithText("IPv4 only").performScrollTo().performClick()
        rule.waitForIdle()
        assertFalse(cfg.ipv4Only)
    }

    @Test
    fun scenarioIsBuiltStepByStepAndDeletedWithTwoTaps() {
        show { NetworkPage(ClumsyConfig(), {}, {}) }
        rule.onNodeWithText("+  New scenario").performScrollTo().performClick()
        rule.onNodeWithText("SAVE").performScrollTo().performClick() // nothing yet: refused
        assertEquals(ToastType.WARNING, TopToast.current.value?.type)
        assertNull(SavedScenarios.byName("Ui test"))

        rule.onNode(hasSetTextAction()).performScrollTo().performTextInput("Ui test")
        rule.onNodeWithText("5s").performScrollTo().performClick()
        rule.onNodeWithText("+ 3G").performScrollTo().performClick()
        rule.onNodeWithText("+ Cut connections").performScrollTo().performClick()
        rule.onNodeWithText("+ 2G").performScrollTo().performClick()
        rule.onAllNodesWithText("✕").onLast().performScrollTo().performClick() // drops 2G, the last step
        rule.onNodeWithText("2. cut connections").performScrollTo().assertIsDisplayed() // one step per row
        rule.onNodeWithText("2G 5s", substring = true).assertDoesNotExist()
        rule.onNodeWithText("SAVE").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("3g:5,cut", SavedScenarios.byName("ui test")?.steps)
        rule.onNodeWithText("Ui test").performScrollTo().assertIsDisplayed()

        rule.onNodeWithContentDescription("DELETE").performScrollTo().performClick() // arms
        assertNotNull(SavedScenarios.byName("Ui test"))
        rule.onNodeWithContentDescription("DELETE").performClick() // confirms
        rule.waitForIdle()
        assertNull(SavedScenarios.byName("Ui test"))
        rule.onNodeWithText("Ui test").assertDoesNotExist()
    }

    @Test
    fun customSettingsAreSavedFromTheNetworkRow() {
        val cfg = ClumsyConfig().let { it.with(Fn.LAG, it.sw(Fn.LAG).copy(enabled = true)) }.copy(lagMs = 321)
        show { FunctionRack(cfg, List(Fn.entries.size) { 0L }, {}, {}) }
        rule.onNodeWithText("Custom").assertIsDisplayed()
        rule.onNodeWithText("SAVE").performClick()
        rule.onNode(hasSetTextAction()).performTextInput("Ui profile")
        rule.onNode(hasSetTextAction()).performImeAction()
        rule.waitForIdle()
        assertEquals(321, SavedProfiles.byName("ui profile")?.config?.lagMs)
        rule.onNodeWithText("Ui profile").assertIsDisplayed() // the row now names it
        rule.onNodeWithText("SAVE").assertDoesNotExist()      // only while Custom
    }

    @Test
    fun filterPresetIsPicked() {
        var picked: String? = null
        show { FilterPage("", { picked = it }, {}) }
        rule.onNodeWithText("UDP only").performScrollTo().performClick()
        assertEquals("udp", picked)
    }

    @Test
    fun captureCanBeOpenedAndDeleted() {
        val f = File(Capture.dir(context.filesDir), "clumsy-20000101-000000.pcap")
        f.parentFile!!.mkdirs()
        f.writeBytes(Capture.header())
        testFiles += f
        show { CapturesPage({}) }
        rule.onNodeWithText(f.name).performScrollTo().performClick()
        rule.onNodeWithText("SHARE").assertIsDisplayed()
        rule.onNodeWithContentDescription("DELETE").performClick()
        assertTrue(f.exists())
        rule.onNodeWithContentDescription("DELETE").performClick()
        rule.waitForIdle()
        assertFalse(f.exists())
        rule.onNodeWithText(f.name).assertDoesNotExist()
    }

    @Test
    fun rackKeysChangeTheConfigAndTheNetworkRowShowsIpv4Only() {
        var cfg by mutableStateOf(ClumsyConfig())
        show { FunctionRack(cfg, List(Fn.entries.size) { 0L }, { cfg = it }, {}) }
        rule.onNodeWithContentDescription("Lag on").performClick() // the row's switch
        rule.waitForIdle()
        assertTrue(cfg.sw(Fn.LAG).enabled)
        rule.onNodeWithText("Custom").assertIsDisplayed() // lag on alone matches no preset
        cfg = cfg.copy(ipv4Only = true)
        rule.onNodeWithText("IPv4 only", substring = true).assertIsDisplayed()
    }

    @Test
    fun pickerTakesAtMostFiveAppsAndWarnsOnTheSixth() {
        val apps = (1..7).map { AppEntry("App $it", "com.example.app$it", system = false) }
        var done: List<String>? = null
        TopToast.current.value?.let(TopToast::dismiss)
        show { AppPickerScreen(apps, emptyList(), onDone = { done = it }) }
        for (n in 1..5) rule.onNodeWithText("App $n").performScrollTo().performClick()
        rule.onNodeWithText("5/5").assertIsDisplayed()
        assertEquals(null, TopToast.current.value)
        rule.onNodeWithText("App 6").performScrollTo().performClick()
        assertEquals(ToastType.WARNING, TopToast.current.value?.type)
        rule.onNodeWithText("App 1").performScrollTo().performClick() // unpick one, then the sixth fits
        rule.onNodeWithText("App 6").performScrollTo().performClick()
        rule.onNodeWithText("DONE").performClick()
        assertEquals((2..6).map { "com.example.app$it" }, done)
    }

    @Test
    fun navBarSwitchesTabs() {
        var tab by mutableStateOf(Tab.HOME)
        show { NavBar(tab, { tab = it }, running = false, recording = false, floating = false) }
        rule.onNodeWithContentDescription(Tab.PROFILES.label).performClick()
        assertEquals(Tab.PROFILES, tab)
        rule.onNodeWithContentDescription(Tab.TRAFFIC.label).assertIsNotSelected().performClick()
        rule.onNodeWithContentDescription(Tab.TRAFFIC.label).assertIsSelected()
    }
}
