package dev.afterbeep.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.afterbeep.ui.components.TriagePrismMark
import dev.afterbeep.ui.screens.GreetingScreen
import dev.afterbeep.ui.screens.InboxScreen
import dev.afterbeep.ui.screens.SettingsScreen
import dev.afterbeep.ui.screens.SetupScreen
import dev.afterbeep.ui.theme.Ab
import dev.afterbeep.ui.theme.TriageTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()
    private val openId = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(Color.Transparent.toArgb()),
        )
        super.onCreate(savedInstanceState)
        openId.value = intent.getStringExtra(EXTRA_OPEN_ID)
        handleStart(intent)
        dev.afterbeep.engine.StatusService.start(this)
        setContent { TriageTheme { Root(vm, openId.value) { openId.value = null } } }
    }

    override fun onResume() {
        super.onResume()
        vm.engine.syncConfig()
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        openId.value = intent.getStringExtra(EXTRA_OPEN_ID)
        handleStart(intent)
    }

    /** From the "Voicemail is paused" notification: start now, or open Wireless debugging and start when it's on. */
    private fun handleStart(intent: android.content.Intent) {
        if (!intent.getBooleanExtra(EXTRA_START, false)) return
        intent.removeExtra(EXTRA_START)
        val needsSwitch = vm.engine.diagnose() != null
        vm.engine.startWhenReady()
        if (needsSwitch) startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
    }

    companion object { const val EXTRA_OPEN_ID = "open_id"; const val EXTRA_START = "start_engine" }
}

enum class Tab(val label: String) { Triage("Triage"), Voices("Voices"), Rules("Rules") }

@Composable
private fun Root(vm: MainViewModel, openId: String?, consumedOpen: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val toast by vm.toast.collectAsStateWithLifecycle()
    val snack = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableStateOf(Tab.Triage) }

    LaunchedEffect(toast) { toast?.let { snack.showSnackbar(it); vm.consumeToast() } }
    LaunchedEffect(openId) { if (openId != null) tab = Tab.Triage }

    Box(Modifier.fillMaxSize().background(Ab.Ink)) {
        if (!settings.onboarded) {
            SetupScreen(vm) { vm.updateSettings { it.copy(onboarded = true) } }
        } else {
            AnimatedContent(tab, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "tab") { t ->
                when (t) {
                    Tab.Triage -> InboxScreen(vm, openId, consumedOpen) { tab = Tab.Rules }
                    Tab.Voices -> GreetingScreen(vm) { tab = Tab.Rules }
                    Tab.Rules -> SettingsScreen(vm)
                }
            }
            // Bottom obsidian scrim prevents text from visibly colliding behind the floating dock
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(118.dp)
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.55f to Ab.Ink.copy(alpha = 0.88f),
                            1f to Ab.Ink,
                        )
                    )
            )
            NavBar(tab, Modifier.align(Alignment.BottomCenter)) { tab = it }
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 92.dp))
    }
}

@Composable
private fun NavBar(current: Tab, modifier: Modifier, onSelect: (Tab) -> Unit) {
    Row(
        modifier
            .navigationBarsPadding()
            .padding(bottom = 16.dp)
            .clip(RoundedCornerShape(50))
            .background(Color(0xD8101218))
            .border(1.dp, Ab.Hairline, RoundedCornerShape(50))
            .padding(5.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Tab.entries.forEach { t ->
            val sel = t == current
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (sel) Ab.Glass3 else Color.Transparent)
                    .then(if (sel) Modifier.border(1.dp, Ab.Hairline, RoundedCornerShape(50)) else Modifier)
                    .clickable { onSelect(t) }
                    .padding(horizontal = if (sel) 16.dp else 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when (t) {
                    Tab.Triage -> TriagePrismMark(size = 18.dp, monochrome = true, tint = if (sel) Ab.Text else Ab.Muted)
                    Tab.Voices -> Icon(Icons.Rounded.GraphicEq, t.label, tint = if (sel) Ab.Text else Ab.Muted, modifier = Modifier.size(18.dp))
                    Tab.Rules -> Icon(Icons.Rounded.Tune, t.label, tint = if (sel) Ab.Text else Ab.Muted, modifier = Modifier.size(18.dp))
                }
                if (sel) {
                    Spacer(Modifier.width(7.dp))
                    Text(t.label, style = MaterialTheme.typography.labelLarge, color = Ab.Text)
                }
            }
        }
    }
}
