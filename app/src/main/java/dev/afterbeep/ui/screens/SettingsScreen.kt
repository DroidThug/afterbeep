package dev.afterbeep.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.afterbeep.TriageApp
import dev.afterbeep.BuildConfig
import dev.afterbeep.data.AppSettings
import dev.afterbeep.ui.MainViewModel
import dev.afterbeep.ui.ScreenPillAccessibilityService
import dev.afterbeep.ui.components.BeepButton
import dev.afterbeep.ui.components.GhostButton
import dev.afterbeep.ui.components.LumaStatusDot
import dev.afterbeep.ui.components.SectionLabel
import dev.afterbeep.ui.theme.Ab

private enum class RulesPage { Root, ScreeningAudio, SystemSecurity, AboutLicense }
private enum class InterceptGroup { Unknown, Known }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: MainViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val status by vm.engineStatus.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val error by vm.lastError.collectAsStateWithLifecycle()
    val usb by vm.engine.usbDebug.collectAsStateWithLifecycle()
    val blocked by vm.engine.grantBlocked.collectAsStateWithLifecycle()
    val ctx = LocalContext.current

    var page by rememberSaveable { mutableStateOf(RulesPage.Root) }
    BackHandler(enabled = page != RulesPage.Root) {
        page = if (page == RulesPage.AboutLicense) RulesPage.SystemSecurity else RulesPage.Root
    }
    var editingGroup by remember { mutableStateOf<InterceptGroup?>(null) }
    var advExpanded by rememberSaveable { mutableStateOf(false) }
    var pendingPermTarget by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val which = pendingPermTarget
        pendingPermTarget = null
        val contactsOk = results[Manifest.permission.READ_CONTACTS] == true ||
            ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val micOk = results[Manifest.permission.RECORD_AUDIO] == true ||
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        when (which) {
            "manualPill" -> if (micOk) vm.updateSettings { it.copy(manualScreenOffer = true) }
            "starred" -> if (contactsOk) vm.updateSettings { it.copy(starredRingThrough = true) }
            "unknownNow" -> if (contactsOk && micOk) vm.updateSettings { it.copy(liveScreenUnknown = true) }
            "knownNow" -> if (contactsOk && micOk) vm.updateSettings { it.copy(liveScreenKnown = true) }
        }
    }

    AnimatedContent(
        targetState = page,
        transitionSpec = {
            if (targetState == RulesPage.Root) {
                (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith (slideOutHorizontally { it / 3 } + fadeOut())
            } else {
                (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 4 } + fadeOut())
            }
        },
        label = "rulesPage",
    ) { current ->
        when (current) {
            RulesPage.Root -> RulesRoot(
                s = s,
                running = status.running,
                paired = s.paired,
                usbDebug = usb,
                onEngineDot = { page = RulesPage.SystemSecurity },
                onRestart = {
                    val reason = vm.engine.diagnose()
                    if (reason != null && s.paired && !reason.startsWith("Connect to Wi-Fi")) {
                        vm.engine.startWhenReady()
                        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } else if (!s.paired) {
                        vm.updateSettings { it.copy(onboarded = false) }
                    } else vm.engine.startWhenReady()
                },
                onToggleStarred = { v ->
                    if (v && ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                        pendingPermTarget = "starred"
                        permLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
                    } else vm.updateSettings { it.copy(starredRingThrough = v) }
                },
                onOpenGroup = { editingGroup = it },
                onToggleManualPill = { v ->
                    if (v && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                        pendingPermTarget = "manualPill"
                        permLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                    } else vm.updateSettings { it.copy(manualScreenOffer = v) }
                },
                onToggleDrop140 = { v -> vm.updateSettings { it.copy(autoDeclineTrai140 = v) } },
                onOpenScreeningAudio = { page = RulesPage.ScreeningAudio },
                onOpenSystem = { page = RulesPage.SystemSecurity },
            )

            RulesPage.ScreeningAudio -> ScreeningAudioSubscreen(
                s = s,
                vm = vm,
                advExpanded = advExpanded,
                onToggleAdv = { advExpanded = !advExpanded },
                onBack = { page = RulesPage.Root },
                onUpdate = { block -> vm.updateSettings(block) },
                onOpenNotif = {
                    ctx.startActivity(
                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                            .putExtra(Settings.EXTRA_CHANNEL_ID, TriageApp.CH_SCREENING)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
                onOpenOverlay = {
                    ctx.startActivity(
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                },
                onOpenA11y = {
                    ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                },
            )

            RulesPage.SystemSecurity -> SystemSecuritySubscreen(
                s = s,
                running = status.running,
                pid = status.pid,
                busy = busy,
                error = error,
                hasSecureSettings = vm.engine.hasSecureSettings,
                grantBlocked = blocked,
                onBack = { page = RulesPage.Root },
                onRestart = {
                    val reason = vm.engine.diagnose()
                    if (reason != null && s.paired && !reason.startsWith("Connect to Wi-Fi")) {
                        vm.engine.startWhenReady()
                        ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } else if (!s.paired) {
                        vm.updateSettings { it.copy(onboarded = false) }
                    } else vm.engine.startWhenReady()
                },
                onStop = { vm.engine.stopEngine() },
                onDebug = {
                    ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                },
                onToggleStatusNotif = { v ->
                    vm.updateSettings { it.copy(statusNotification = v) }
                    if (v) dev.afterbeep.engine.StatusService.start(ctx) else dev.afterbeep.engine.StatusService.stop(ctx)
                },
                onAddTile = {
                    ctx.getSystemService(android.app.StatusBarManager::class.java).requestAddTileService(
                        android.content.ComponentName(ctx, dev.afterbeep.engine.VoicemailTile::class.java),
                        "Triage",
                        android.graphics.drawable.Icon.createWithResource(ctx, dev.afterbeep.R.drawable.ic_stat_beep),
                        ctx.mainExecutor,
                    ) { }
                },
                onToggleLockDbg = { v -> vm.updateSettings { it.copy(lockDebugging = v) } },
                onToggleAutoBoot = { v -> vm.updateSettings { it.copy(autoStart = v) } },
                onOpenAbout = { page = RulesPage.AboutLicense },
            )

            RulesPage.AboutLicense -> AboutLicenseSubscreen(onBack = { page = RulesPage.SystemSecurity })
        }
    }

    // Option A: Tap-to-configure Intercept Bottom Sheet
    val group = editingGroup
    if (group != null) {
        val isUnknown = group == InterceptGroup.Unknown
        val currentMode = if (isUnknown) {
            when {
                s.liveScreenUnknown -> "now"
                s.unknownVoicemail -> "delay"
                else -> "off"
            }
        } else {
            when {
                s.liveScreenKnown -> "now"
                s.knownVoicemail -> "delay"
                else -> "off"
            }
        }

        ModalBottomSheet(
            onDismissRequest = { editingGroup = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Color(0xFF13161C),
            contentColor = Ab.Text,
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 34.dp)) {
                Text(
                    if (isUnknown) "Unknown callers" else "Saved contacts",
                    style = MaterialTheme.typography.titleLarge,
                    color = Ab.Text,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    if (isUnknown) "Unsaved numbers" else "Non-starred contacts",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ab.Muted,
                )
                Spacer(Modifier.height(16.dp))

                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(20.dp))
                        .background(Ab.Glass1)
                        .border(1.dp, Ab.Hairline, RoundedCornerShape(20.dp))
                ) {
                    ModeOptionRow("Ring normally", "Do not intercept automatically", currentMode == "off") {
                        vm.updateSettings {
                            if (isUnknown) it.copy(liveScreenUnknown = false, unknownVoicemail = false)
                            else it.copy(liveScreenKnown = false, knownVoicemail = false)
                        }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ModeOptionRow("Voicemail after ${s.ringSeconds}s", "Answer silently and record a message", currentMode == "delay") {
                        vm.updateSettings {
                            if (isUnknown) it.copy(liveScreenUnknown = false, unknownVoicemail = true)
                            else it.copy(liveScreenKnown = false, knownVoicemail = true)
                        }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ModeOptionRow("Screen immediately", "Live captions with instant takeover", currentMode == "now") {
                        val needC = ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED
                        val needM = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
                        if (needC || needM) {
                            pendingPermTarget = if (isUnknown) "unknownNow" else "knownNow"
                            permLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.RECORD_AUDIO))
                        } else {
                            vm.updateSettings {
                                if (isUnknown) it.copy(liveScreenUnknown = true)
                                else it.copy(liveScreenKnown = true)
                            }
                        }
                    }
                }

                // Sliders live strictly inside the Voicemail delay option (hidden elsewhere!)
                AnimatedVisibility(visible = currentMode == "delay") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(Ab.Glass1)
                            .border(1.dp, Ab.Hairline, RoundedCornerShape(20.dp))
                    ) {
                        SliderRow("Answer after", "${s.ringSeconds} s", s.ringSeconds.toFloat(), 3f..40f) { v ->
                            vm.updateSettings { it.copy(ringSeconds = v.toInt()) }
                        }
                        HorizontalDivider(color = Ab.Hairline)
                        SliderRow("Longest message", "${s.maxSeconds / 60}:%02d".format(s.maxSeconds % 60), s.maxSeconds.toFloat(), 30f..300f) { v ->
                            vm.updateSettings { it.copy(maxSeconds = (v / 10).toInt() * 10) }
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))
                BeepButton("Done", Modifier.fillMaxWidth()) { editingGroup = null }
            }
        }
    }
}

@Composable
private fun RulesRoot(
    s: AppSettings,
    running: Boolean,
    paired: Boolean,
    usbDebug: Boolean,
    onEngineDot: () -> Unit,
    onRestart: () -> Unit,
    onToggleStarred: (Boolean) -> Unit,
    onOpenGroup: (InterceptGroup) -> Unit,
    onToggleManualPill: (Boolean) -> Unit,
    onToggleDrop140: (Boolean) -> Unit,
    onOpenScreeningAudio: () -> Unit,
    onOpenSystem: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Ab.Ink)
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 134.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Rules", style = MaterialTheme.typography.headlineMedium, color = Ab.Text)
                Text("How incoming calls are handled", style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
            }
            LumaStatusDot(
                color = if (running) Ab.Mint else Ab.Red,
                pulsing = true,
                onClick = onEngineDot,
            )
        }

        // Conditional banner: ONLY shown when offline or USB debugging is off
        if (!running) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Ab.Red.copy(alpha = 0.10f))
                    .border(1.dp, Ab.Red.copy(alpha = 0.28f), RoundedCornerShape(18.dp))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Ab.Red))
                Spacer(Modifier.width(10.dp))
                Text("Bridge offline — calls ring normally", style = MaterialTheme.typography.bodySmall, color = Ab.Text, modifier = Modifier.weight(1f))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Ab.Text)
                        .clickable(onClick = onRestart)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(if (paired) "Restart" else "Pair", style = MaterialTheme.typography.labelMedium, color = Ab.Ink)
                }
            }
        } else if (paired && !usbDebug) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Ab.Amber.copy(alpha = 0.10f))
                    .border(1.dp, Ab.Amber.copy(alpha = 0.26f), RoundedCornerShape(18.dp))
                    .clickable(onClick = onEngineDot)
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(Ab.Amber))
                Spacer(Modifier.width(10.dp))
                Text("USB debugging is off — engine stops off Wi-Fi", style = MaterialTheme.typography.bodySmall, color = Ab.Text, modifier = Modifier.weight(1f))
            }
        }

        // Tier 1: Ring Through
        SectionLabel("Ring Through", dotColor = Ab.Mint, modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            ToggleRow("Starred contacts", "Always ring normally — never intercepted", s.starredRingThrough, Ab.Mint, onChange = onToggleStarred)
        }

        // Tier 2: Intercept (Unified Screen + Voicemail — Option A tap-to-configure rows!)
        SectionLabel("Intercept", dotColor = Ab.Coral, modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            val unkLabel = when {
                s.liveScreenUnknown -> "Screen now"
                s.unknownVoicemail -> "After ${s.ringSeconds}s"
                else -> "Ring norm."
            }
            val knownLabel = when {
                s.liveScreenKnown -> "Screen now"
                s.knownVoicemail -> "After ${s.ringSeconds}s"
                else -> "Ring norm."
            }
            NavRow("Unknown callers", "Unsaved numbers", unkLabel) { onOpenGroup(InterceptGroup.Unknown) }
            HorizontalDivider(color = Ab.Hairline)
            NavRow("Saved contacts", "Non-starred contacts", knownLabel) { onOpenGroup(InterceptGroup.Known) }
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow("“Screen call” pill", "Show while ringing, locked & unlocked", s.manualScreenOffer, Ab.Coral, onChange = onToggleManualPill)
        }

        // Tier 3: Auto-Drop
        SectionLabel("Auto-Drop", dotColor = Ab.Red, modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            ToggleRow("Decline TRAI 140- spam", "Drops immediately and logs to Blocked", s.autoDeclineTrai140, Ab.Red, onChange = onToggleDrop140)
        }

        // Sub-screens
        SectionLabel("More", modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            NavRow("Screening & Audio", "Dead-air prompt, ring boost, tuning", "") { onOpenScreeningAudio() }
            HorizontalDivider(color = Ab.Hairline)
            NavRow("System & Security", "Engine controls, debugging lock, reboot", "") { onOpenSystem() }
        }

        Text(
            "Triage ${BuildConfig.VERSION_NAME} · On-device",
            style = MaterialTheme.typography.bodySmall,
            color = Ab.Faint,
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScreeningAudioSubscreen(
    s: AppSettings,
    vm: MainViewModel,
    advExpanded: Boolean,
    onToggleAdv: () -> Unit,
    onBack: () -> Unit,
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onOpenNotif: () -> Unit,
    onOpenOverlay: () -> Unit,
    onOpenA11y: () -> Unit,
) {
    val ctx = LocalContext.current
    val overlayOk = Settings.canDrawOverlays(ctx)
    val pillOk = ScreenPillAccessibilityService.instance != null
    var hasKey by remember { mutableStateOf(vm.hasCloudKey()) }
    var keyDraft by remember { mutableStateOf("") }
    var cloudAdvExpanded by rememberSaveable { mutableStateOf(false) }
    var promptTab by rememberSaveable { mutableStateOf(0) } // 0 = Unknown callers, 1 = Saved contacts
    var showContactsRiskSheet by remember { mutableStateOf(false) }
    var testingKey by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .background(Ab.Ink)
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 134.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SubHeader("Screening & Audio", onBack)
        GlassGroup {
            ToggleRow("Silent on this phone", "Caller audio stays off earpiece and speaker", s.silenceLocal, Ab.Text) { v ->
                onUpdate { it.copy(silenceLocal = v) }
            }
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow("Dead-air prompt", "Ask once after ${s.deadAirPromptSeconds} s silence, end ${s.deadAirHangupSeconds} s later", s.deadAirPromptEnabled, Ab.Text) { v ->
                onUpdate { it.copy(deadAirPromptEnabled = v) }
            }
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow("Boost ring on auto-screen", "Keep synthetic ring audible during calls", s.boostSyntheticRing, Ab.Text) { v ->
                onUpdate { it.copy(boostSyntheticRing = v) }
            }
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow("Tag TRAI 1600- calls", "Badge bank & service calls in Triage", s.tagTrai1600, Ab.Amber) { v ->
                onUpdate { it.copy(tagTrai1600 = v) }
            }
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow("Multilingual captions", "Offline en-IN, hi-IN, kn-IN, te-IN (Android 14+)", s.multilingualLocalStt, Ab.Text) { v ->
                onUpdate { it.copy(multilingualLocalStt = v) }
            }
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow("Romanize Indic captions", "Show native scripts in Latin letters (e.g. namaste)", s.romanizeLocalTranscript, Ab.Text) { v ->
                onUpdate { it.copy(romanizeLocalTranscript = v) }
            }
        }

        SectionLabel("Permissions", modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            NavRow("Dialer pill", if (pillOk) "Active on lock screen" else "Tap to enable in Accessibility", if (pillOk) "On" else "Off", trailingColor = if (pillOk) Ab.Mint else Ab.Amber, onClick = onOpenA11y)
            HorizontalDivider(color = Ab.Hairline)
            NavRow("Overlay", if (overlayOk) "Allowed" else "Tap to allow", if (overlayOk) "On" else "Off", trailingColor = if (overlayOk) Ab.Mint else Ab.Amber, onClick = onOpenOverlay)
            HorizontalDivider(color = Ab.Hairline)
            NavRow("Call screening alerts", "Banners & lock-screen display", "", onClick = onOpenNotif)
        }

        SectionLabel("Cloud Intelligence (Opt-In)", modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            ToggleRow(
                "Cloud intelligence",
                "Optional Gemini (${dev.afterbeep.cloud.GeminiTextClient.MODEL}) · BYO key",
                s.cloudIntelligenceEnabled,
                Ab.Text,
            ) { v ->
                onUpdate { it.copy(cloudIntelligenceEnabled = v) }
            }
            AnimatedVisibility(s.cloudIntelligenceEnabled) {
                Column {
                    HorizontalDivider(color = Ab.Hairline)
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            if (hasKey) "API key saved (encrypted in Keystore)" else "Gemini API key",
                            style = MaterialTheme.typography.titleMedium,
                            color = Ab.Text,
                        )
                        if (!hasKey) {
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Save or test a valid key to enable chips & TL;DR.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Ab.Amber,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = keyDraft,
                            onValueChange = { keyDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            placeholder = {
                                Text(
                                    if (hasKey) "•••••••• (enter new key to replace)" else "Paste AIza… key",
                                    color = Ab.Faint,
                                )
                            },
                            shape = RoundedCornerShape(14.dp),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Ab.HairlineHi,
                                unfocusedBorderColor = Ab.Hairline,
                                cursorColor = Ab.Text,
                                focusedTextColor = Ab.Text,
                                unfocusedTextColor = Ab.Text,
                            ),
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            BeepButton(
                                text = "Save",
                                modifier = Modifier.weight(1f),
                                enabled = keyDraft.isNotBlank(),
                            ) {
                                vm.saveCloudKey(keyDraft) { saved ->
                                    hasKey = saved
                                    keyDraft = ""
                                }
                            }
                            GhostButton(
                                text = if (testingKey) "Testing…" else "Test key",
                                modifier = Modifier.weight(1f),
                            ) {
                                if (!testingKey) {
                                    testingKey = true
                                    vm.testCloudKey(keyDraft) { ok, _ ->
                                        testingKey = false
                                        if (ok) {
                                            hasKey = vm.hasCloudKey()
                                            keyDraft = ""
                                        }
                                    }
                                }
                            }
                            if (hasKey) {
                                GhostButton(
                                    text = "Clear",
                                    color = Ab.Red,
                                    onClick = {
                                        vm.clearCloudKey()
                                        hasKey = false
                                        keyDraft = ""
                                    },
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ToggleRow(
                        "Dynamic quick-reply chips",
                        "Suggest 3 replies mid-call from caller text",
                        s.cloudDynamicChips,
                        Ab.Text,
                        enabled = hasKey,
                    ) { v ->
                        onUpdate { it.copy(cloudDynamicChips = v) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ToggleRow(
                        "Post-call 1-line TL;DR",
                        "Add a short summary and tag in Triage",
                        s.cloudInboxSummary,
                        Ab.Text,
                        enabled = hasKey,
                    ) { v ->
                        onUpdate { it.copy(cloudInboxSummary = v) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ToggleRow(
                        "Live cloud captions",
                        "gemini-transcribe-live-1 · auto-fallback to local",
                        s.cloudLiveSttEnabled,
                        Ab.Text,
                        enabled = hasKey,
                    ) { v ->
                        onUpdate { it.copy(cloudLiveSttEnabled = v) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ToggleRow(
                        "Autonomous AI receptionist",
                        "gemini-4-live · native audio with urgent ring & spam drop",
                        s.cloudAutonomousEnabled,
                        Ab.Coral,
                        enabled = hasKey,
                    ) { v ->
                        onUpdate { it.copy(cloudAutonomousEnabled = v) }
                    }
                    AnimatedVisibility(s.cloudAutonomousEnabled) {
                        Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 12.dp)) {
                            Text("AI model", style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
                            Spacer(Modifier.height(6.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                dev.afterbeep.cloud.GeminiLiveAgentClient.AVAILABLE_MODELS.forEach { model ->
                                    val sel = s.cloudLiveModel == model
                                    val shortLabel = model.removePrefix("gemini-")
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(50))
                                            .background(if (sel) Ab.Text else Ab.Glass2)
                                            .border(1.dp, if (sel) Ab.Text else Ab.Hairline, RoundedCornerShape(50))
                                            .clickable { onUpdate { it.copy(cloudLiveModel = model) } }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            shortLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (sel) Ab.Ink else Ab.Muted,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            if (s.cloudLiveModel != dev.afterbeep.cloud.GeminiLiveAgentClient.DEFAULT_MODEL) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Auto-falls back to gemini-4-live if rate-limited or unavailable.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Ab.Faint,
                                )
                            }
                            Spacer(Modifier.height(10.dp))
                            Text("AI voice", style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
                            Spacer(Modifier.height(6.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                dev.afterbeep.cloud.GeminiLiveAgentClient.AVAILABLE_VOICES.forEach { voice ->
                                    val sel = s.cloudLiveVoice.equals(voice, ignoreCase = true)
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(50))
                                            .background(if (sel) Ab.Text else Ab.Glass2)
                                            .border(1.dp, if (sel) Ab.Text else Ab.Hairline, RoundedCornerShape(50))
                                            .clickable { onUpdate { it.copy(cloudLiveVoice = voice) } }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            voice,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (sel) Ab.Ink else Ab.Muted,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { cloudAdvExpanded = !cloudAdvExpanded }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Advanced", style = MaterialTheme.typography.titleMedium, color = Ab.Text)
                            Text(
                                if (s.cloudUnknownOnly) "Saved contacts stay 100% local" else "Saved contacts may use Gemini",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (s.cloudUnknownOnly) Ab.Mint else Ab.Amber,
                            )
                        }
                        Icon(Icons.Rounded.ExpandMore, null, tint = Ab.Muted)
                    }
                    AnimatedVisibility(cloudAdvExpanded) {
                        Column {
                            HorizontalDivider(color = Ab.Hairline)
                            ToggleRow(
                                "Unknown callers only",
                                "Keep saved contacts strictly on-device",
                                s.cloudUnknownOnly,
                                Ab.Mint,
                            ) { wantUnknownOnly ->
                                if (wantUnknownOnly) {
                                    // Immediately re-enable local-only guard with no dialog
                                    onUpdate { it.copy(cloudUnknownOnly = true) }
                                } else {
                                    // Show explicit risk confirmation before sending saved contacts to cloud
                                    showContactsRiskSheet = true
                                }
                            }
                            HorizontalDivider(color = Ab.Hairline)
                            ToggleRow(
                                "Match caller's language",
                                "Automatically switch to Hindi, Kannada, Telugu, etc.",
                                s.cloudAgentAutoLangMatch,
                                Ab.Mint,
                            ) { v ->
                                onUpdate { it.copy(cloudAgentAutoLangMatch = v) }
                            }
                            HorizontalDivider(color = Ab.Hairline)
                            SliderRow(
                                "AI call limit",
                                "${s.cloudAgentMaxMinutes} min",
                                s.cloudAgentMaxMinutes.toFloat(),
                                1f..10f,
                            ) { v ->
                                onUpdate { it.copy(cloudAgentMaxMinutes = v.toInt().coerceIn(1, 10)) }
                            }
                            HorizontalDivider(color = Ab.Hairline)
                            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp)) {
                                Text("AI receptionist prompt", style = MaterialTheme.typography.titleMedium, color = Ab.Text)
                                Text(
                                    "Leave blank to use default “speaking on behalf of…” prompt.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Ab.Muted,
                                )
                                if (!s.cloudUnknownOnly) {
                                    Spacer(Modifier.height(8.dp))
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(50))
                                            .background(Ab.Glass2)
                                            .border(1.dp, Ab.Hairline, RoundedCornerShape(50))
                                            .padding(3.dp),
                                    ) {
                                        listOf("Unknown callers", "Saved contacts").forEachIndexed { idx, label ->
                                            val sel = promptTab == idx
                                            Box(
                                                Modifier
                                                    .weight(1f)
                                                    .clip(RoundedCornerShape(50))
                                                    .background(if (sel) Ab.Text else Color.Transparent)
                                                    .clickable { promptTab = idx }
                                                    .padding(vertical = 7.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                Text(
                                                    label,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = if (sel) Ab.Ink else Ab.Muted,
                                                )
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                val editingKnown = !s.cloudUnknownOnly && promptTab == 1
                                OutlinedTextField(
                                    value = if (editingKnown) s.cloudAgentKnownPrompt else s.cloudAgentPrompt,
                                    onValueChange = { txt ->
                                        onUpdate {
                                            if (editingKnown) it.copy(cloudAgentKnownPrompt = txt)
                                            else it.copy(cloudAgentPrompt = txt)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    minLines = 3,
                                    placeholder = {
                                        Text(
                                            if (editingKnown) {
                                                "Optional prompt for saved contacts (blank = same as unknown callers)"
                                            } else {
                                                dev.afterbeep.cloud.GeminiLiveAgentClient.DEFAULT_SYSTEM_PROMPT
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Ab.Faint,
                                        )
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = Ab.HairlineHi,
                                        unfocusedBorderColor = Ab.Hairline,
                                        cursorColor = Ab.Text,
                                        focusedTextColor = Ab.Text,
                                        unfocusedTextColor = Ab.Text,
                                    ),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text("Opening line instruction", style = MaterialTheme.typography.titleMedium, color = Ab.Text)
                                Text(
                                    "Turn-1 instruction sent as soon as the call connects (leave blank for default Indian English opener).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Ab.Muted,
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = if (editingKnown) s.cloudAgentKnownOpeningPrompt else s.cloudAgentOpeningPrompt,
                                    onValueChange = { txt ->
                                        onUpdate {
                                            if (editingKnown) it.copy(cloudAgentKnownOpeningPrompt = txt)
                                            else it.copy(cloudAgentOpeningPrompt = txt)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    minLines = 2,
                                    placeholder = {
                                        Text(
                                            if (editingKnown) {
                                                "Optional opener for saved contacts (blank = same as unknown callers)"
                                            } else {
                                                dev.afterbeep.cloud.GeminiLiveAgentClient.DEFAULT_OPENING_TURN
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = Ab.Faint,
                                        )
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = Ab.HairlineHi,
                                        unfocusedBorderColor = Ab.Hairline,
                                        cursorColor = Ab.Text,
                                        focusedTextColor = Ab.Text,
                                        unfocusedTextColor = Ab.Text,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        SectionLabel("Tuning", modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onToggleAdv).padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Advanced Audio", style = MaterialTheme.typography.titleMedium, color = Ab.Text)
                    Text("Lead pad, comfort noise, screenshot privacy", style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
                }
                Icon(Icons.Rounded.ExpandMore, null, tint = Ab.Muted)
            }
            AnimatedVisibility(advExpanded) {
                Column {
                    HorizontalDivider(color = Ab.Hairline)
                    SliderRow("Reply onset pad", "${s.ttsLeadPadMs} ms", s.ttsLeadPadMs.toFloat(), 0f..300f) { v ->
                        onUpdate { it.copy(ttsLeadPadMs = (v / 10).toInt() * 10) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    val dbfsLabel = if (s.comfortNoiseLsb <= 0) "Off" else {
                        val db = (20.0 * kotlin.math.log10(s.comfortNoiseLsb / 32768.0)).toInt()
                        "${s.comfortNoiseLsb} LSB ($db dBFS)"
                    }
                    SliderRow("Comfort noise floor", dbfsLabel, s.comfortNoiseLsb.toFloat(), 0f..64f) { v ->
                        onUpdate { it.copy(comfortNoiseLsb = v.toInt()) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    SliderRow("Dead-air prompt after", "${s.deadAirPromptSeconds} s", s.deadAirPromptSeconds.toFloat(), 4f..25f) { v ->
                        onUpdate { it.copy(deadAirPromptSeconds = v.toInt()) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    SliderRow("Hang up after prompt", "${s.deadAirHangupSeconds} s", s.deadAirHangupSeconds.toFloat(), 3f..20f) { v ->
                        onUpdate { it.copy(deadAirHangupSeconds = v.toInt()) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ToggleRow("Block screenshots", "Hide live screening from captures & recents", s.flagSecureScreening, Ab.Text) { v ->
                        onUpdate { it.copy(flagSecureScreening = v) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ToggleRow("Mark voicemail as missed", "Flip answered Call Log rows to Missed (type 3)", s.markVoicemailAsMissed, Ab.Mint) { v ->
                        onUpdate { it.copy(markVoicemailAsMissed = v) }
                    }
                    val addVmLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission()
                    ) { granted ->
                        onUpdate { it.copy(syncVoicemailsToCallLog = granted) }
                    }
                    HorizontalDivider(color = Ab.Hairline)
                    ToggleRow(
                        "Sync to system Voicemail tab",
                        "Best with Google Phone dialer (VoicemailContract)",
                        s.syncVoicemailsToCallLog,
                        Ab.Mint,
                    ) { want ->
                        if (!want) {
                            onUpdate { it.copy(syncVoicemailsToCallLog = false) }
                        } else if (
                            androidx.core.content.ContextCompat.checkSelfPermission(
                                ctx,
                                android.Manifest.permission.ADD_VOICEMAIL,
                            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        ) {
                            onUpdate { it.copy(syncVoicemailsToCallLog = true) }
                        } else {
                            addVmLauncher.launch(android.Manifest.permission.ADD_VOICEMAIL)
                        }
                    }
                }
            }
        }
    }

    if (showContactsRiskSheet) {
        ModalBottomSheet(
            onDismissRequest = { showContactsRiskSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = Color(0xFF13161C),
            contentColor = Ab.Text,
        ) {
            Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
                Text("Allow saved contacts in cloud?", style = MaterialTheme.typography.titleLarge, color = Ab.Text)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Turning off “Unknown callers only” will send live and post-call transcripts from your saved contacts to Google's Gemini API using your API key.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Ab.Muted,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Caller names and phone numbers are not sent, only the conversation text. You can turn this back on anytime.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ab.Faint,
                )
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BeepButton("Keep local", Modifier.weight(1f)) {
                        showContactsRiskSheet = false
                    }
                    GhostButton(
                        text = "Allow contacts",
                        modifier = Modifier.weight(1f),
                        color = Ab.Amber,
                        onClick = {
                            onUpdate { it.copy(cloudUnknownOnly = false) }
                            showContactsRiskSheet = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SystemSecuritySubscreen(
    s: AppSettings,
    running: Boolean,
    pid: Int?,
    busy: String?,
    error: String?,
    hasSecureSettings: Boolean,
    grantBlocked: Boolean,
    onBack: () -> Unit,
    onRestart: () -> Unit,
    onStop: () -> Unit,
    onDebug: () -> Unit,
    onToggleStatusNotif: (Boolean) -> Unit,
    onAddTile: () -> Unit,
    onToggleLockDbg: (Boolean) -> Unit,
    onToggleAutoBoot: (Boolean) -> Unit,
    onOpenAbout: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Ab.Ink)
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 134.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SubHeader("System & Security", onBack)

        SectionLabel("Engine")
        GlassGroup(padding = 14.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (running) "Listening" else "Offline", style = MaterialTheme.typography.titleMedium, color = Ab.Text)
                    Text(
                        if (running && pid != null) "On-device call bridge · pid $pid" else "On-device call bridge",
                        style = MaterialTheme.typography.bodySmall,
                        color = Ab.Muted,
                    )
                }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background((if (running) Ab.Mint else Ab.Red).copy(alpha = 0.12f))
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                ) {
                    Text(if (running) "Healthy" else "Stopped", style = MaterialTheme.typography.labelSmall, color = if (running) Ab.Mint else Ab.Red)
                }
            }
            Spacer(Modifier.height(12.dp))
            if (busy != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Ab.Text)
                    Spacer(Modifier.width(10.dp))
                    Text(busy, style = MaterialTheme.typography.bodySmall, color = Ab.Text)
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BeepButton(if (running) "Restart" else "Start", Modifier.weight(1f), onClick = onRestart)
                    if (running) GhostButton("Stop", Modifier.weight(1f), color = Ab.Red, onClick = onStop)
                    GhostButton("Debug", Modifier.weight(1f), onClick = onDebug)
                }
            }
            error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = Ab.Red)
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "If screened audio ever sounds silent or distorted, toggle Airplane Mode on for 5 s → off to reset the modem audio session.",
                style = MaterialTheme.typography.bodySmall,
                color = Ab.Faint,
            )
        }

        SectionLabel("System", modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            ToggleRow("Status notification", "Always show whether Triage is active", s.statusNotification, Ab.Text, onChange = onToggleStatusNotif)
            HorizontalDivider(color = Ab.Hairline)
            NavRow("Quick Settings tile", "Add Triage on/off to pull-down shade", "Add", onClick = onAddTile)
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow("Lock debugging to trusted devices", "Auto-reject unknown USB or Wi-Fi prompts", s.lockDebugging, Ab.Text, onChange = onToggleLockDbg)
            HorizontalDivider(color = Ab.Hairline)
            ToggleRow(
                "Restart after reboot",
                if (hasSecureSettings) "Re-arm quietly on Wi-Fi after startup" else "Start engine once to grant permission",
                s.autoStart && hasSecureSettings,
                Ab.Text,
                enabled = hasSecureSettings,
                onChange = onToggleAutoBoot,
            )
            if (grantBlocked && !hasSecureSettings) {
                Text(
                    "Turn on Developer options → Disable permission monitoring, then tap Restart.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Ab.Amber,
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                )
            }
        }

        SectionLabel("About", modifier = Modifier.padding(top = 6.dp))
        GlassGroup {
            NavRow(
                "About & License",
                "Triage v${BuildConfig.VERSION_NAME} · MIT License",
                "MIT",
                onClick = onOpenAbout,
            )
        }
    }
}

@Composable
private fun AboutLicenseSubscreen(onBack: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Ab.Ink)
            .statusBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 134.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SubHeader("About & License", onBack)

        GlassGroup(padding = 16.dp) {
            Text("Triage", style = MaterialTheme.typography.titleLarge, color = Ab.Text)
            Spacer(Modifier.height(2.dp))
            Text(
                "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                style = MaterialTheme.typography.labelMedium,
                color = Ab.Muted,
            )
            Spacer(Modifier.height(10.dp))
            Text(
                "On-device call screening and voicemail. Derived from Afterbeep, licensed under the MIT License.",
                style = MaterialTheme.typography.bodySmall,
                color = Ab.Muted,
            )
        }

        SectionLabel("MIT License", modifier = Modifier.padding(top = 4.dp))
        GlassGroup(padding = 16.dp) {
            Text(
                """
                MIT License

                Copyright (c) 2026 Sai Vishal (DroidThug)
                Copyright (c) 2026 Vivek Agarwal (original Afterbeep)

                Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

                The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

                THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
                """.trimIndent(),
                style = MaterialTheme.typography.bodySmall,
                color = Ab.Muted,
            )
        }

        SectionLabel("Third-Party Notices", modifier = Modifier.padding(top = 4.dp))
        GlassGroup(padding = 16.dp) {
            Text(
                "• Afterbeep — upstream base by Vivek Agarwal (MIT)\n" +
                    "• libadb-android (Apache-2.0 / GPL-3.0)\n" +
                    "• OkHttp (Apache-2.0)\n" +
                    "• Bouncy Castle (MIT)\n" +
                    "• Conscrypt (Apache-2.0)\n" +
                    "• AndroidX & Jetpack Compose (Apache-2.0)",
                style = MaterialTheme.typography.bodySmall,
                color = Ab.Muted,
            )
        }
    }
}

@Composable
private fun SubHeader(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(Ab.Glass1).border(1.dp, Ab.Hairline, CircleShape).clickable(onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back", tint = Ab.Text, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, color = Ab.Text)
    }
}

@Composable
private fun GlassGroup(padding: androidx.compose.ui.unit.Dp = 0.dp, content: @Composable () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Ab.Glass1)
            .border(1.dp, Ab.Hairline, RoundedCornerShape(22.dp))
            .padding(padding)
    ) { content() }
}

@Composable
private fun NavRow(title: String, subtitle: String, trailing: String, trailingColor: Color = Ab.Muted, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Ab.Text)
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
        }
        if (trailing.isNotBlank()) {
            Text(trailing, style = MaterialTheme.typography.labelMedium, color = trailingColor)
            Spacer(Modifier.width(4.dp))
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = Ab.Faint, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun ModeOptionRow(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Ab.Text)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
        }
        if (selected) {
            Icon(Icons.Rounded.Check, null, tint = Ab.Text, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    accent: Color,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = if (enabled) Ab.Text else Ab.Faint)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Ab.Muted)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Ab.Ink,
                checkedTrackColor = accent,
                checkedBorderColor = accent,
                uncheckedThumbColor = Ab.Muted,
                uncheckedTrackColor = Ab.Glass2,
                uncheckedBorderColor = Ab.Hairline,
            ),
        )
    }
}

@Composable
private fun SliderRow(title: String, value: String, current: Float, range: ClosedFloatingPointRange<Float>, onDone: (Float) -> Unit) {
    var v by remember(current) { mutableFloatStateOf(current) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = Ab.Text, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.labelMedium, color = Ab.Muted)
        }
        Slider(
            value = v,
            onValueChange = { v = it; onDone(it) },
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Ab.Text,
                activeTrackColor = Ab.Text.copy(alpha = 0.85f),
                inactiveTrackColor = Ab.Glass2,
            ),
        )
    }
}
