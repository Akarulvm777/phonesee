package com.phonecam.app

import androidx.activity.ComponentActivity
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun controller() = CameraController(rule.activity, rule.activity, PreviewView(rule.activity))

    @Test fun main() {
        val c = controller()
        c.debugFill()
        rule.setContent { PhoneCamTheme { CameraScreen(c, false) {} } }
        rule.onRoot().captureRoboImage("build/screens/phone-main.png")
    }

    @Test fun settings() {
        val c = controller()
        c.debugFill()
        rule.setContent { PhoneCamTheme { androidx.compose.material3.Surface(Modifier.fillMaxSize()) { SettingsSheet(c) } } }
        rule.onRoot().captureRoboImage("build/screens/phone-settings.png")
    }

    @Test fun wifi() {
        val c = controller()
        c.debugFill(); c.debugWifi()
        rule.setContent { PhoneCamTheme { androidx.compose.material3.Surface(Modifier.fillMaxSize()) { WifiSheet(c) } } }
        rule.onRoot().captureRoboImage("build/screens/phone-wifi.png")
    }

    @Test fun mainWaitingWifi() {
        val c = controller()
        c.debugFill(); c.debugWifi()
        rule.setContent { PhoneCamTheme { CameraScreen(c, false) {} } }
        rule.onRoot().captureRoboImage("build/screens/phone-main-wifi.png")
    }
}
