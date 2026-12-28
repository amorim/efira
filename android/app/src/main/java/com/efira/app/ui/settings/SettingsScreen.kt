package com.efira.app.ui.settings

import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.core.CellFiles
import com.efira.app.core.LengthUnits
import com.efira.app.core.ThemeMode
import com.efira.app.ui.components.clearOfSides
import com.efira.app.ui.modem.readingWidth
import com.efira.app.ui.files.FilesSettingsGroup
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.glassPage
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * App-wide settings page, with SettingsFooter at the bottom; [onShowFile] shows a cell file on the map,
 * [onCollected] a collected cell's site.
 */
@Composable
fun SettingsScreen(services: EfiraApp.Services, onShowFile: (CellFiles.Entry) -> Unit, onCollected: (com.efira.app.core.CollectedCell) -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val settings = services.settings
    val theme by settings.theme.collectAsStateWithLifecycle()
    val glassOn by settings.glass.collectAsStateWithLifecycle()
    val splashOn by settings.splashAnimation.state.collectAsStateWithLifecycle()
    val locationAlways by settings.locationAlways.state.collectAsStateWithLifecycle()
    val barButtonRight by settings.barButtonRight.state.collectAsStateWithLifecycle()
    val lengthUnits by settings.lengthUnits.state.collectAsStateWithLifecycle()
    val keepScreenOn by settings.keepScreenOn.state.collectAsStateWithLifecycle()
    val shotButton by settings.screenshotButton.state.collectAsStateWithLifecycle()
    val shotCaption by settings.screenshotCaption.state.collectAsStateWithLifecycle()
    val shotFullPage by settings.screenshotFullPage.state.collectAsStateWithLifecycle()
    val shotTrim by settings.screenshotTrim.state.collectAsStateWithLifecycle()
    val diagMemoryDevice by settings.modemDiagMemoryDevice.state.collectAsStateWithLifecycle()
    val rawDiag by settings.modemRawDiag.state.collectAsStateWithLifecycle()
    val menuOverPort by settings.shannonMenuOverPort.state.collectAsStateWithLifecycle()
    // Phones without the vendor's engineering interface; on a Pixel only in a debug build.
    val menuPortOffered = remember { com.efira.app.modem.sec.ShannonForcing.portOffered }
    val root by services.modem.rootAccess.collectAsStateWithLifecycle()
    // Shannon's diagnostic port and a Qualcomm modem's DIAG are root's alone.
    val rooted = root == com.efira.app.modem.qc.RootAccess.GRANTED
    // Modem family as ModemMonitor reads it; it changes once if UNISOC is ruled out.
    val family by services.modem.family.collectAsStateWithLifecycle()
    val shannon = family == com.efira.app.modem.SourceKind.SHANNON
    val unisoc = family == com.efira.app.modem.SourceKind.UNISOC
    val qualcomm = family == com.efira.app.modem.SourceKind.QUALCOMM
    // A Pixel's MediaTek modem has no log the helper can read, so there is nothing to record.
    val mediatekModem = family == com.efira.app.modem.SourceKind.MEDIATEK
    val mediatek = remember(mediatekModem) { mediatekModem && !com.efira.app.modem.mtk.MediatekSource.onTensor() }
    val modemState by services.modem.state.collectAsStateWithLifecycle()
    val samsungWindowOffered = remember { services.modem.samsungWindow.available() } && modemState.source?.rooted != true
    // A Samsung phone's modem that root does not read: its own logger comes through Shizuku.
    val samsungLogOffered = (shannon || qualcomm) && services.modem.samsungLogHere && (modemState.source?.rooted != true || services.modem.readsWithoutRoot)
    // A MediaTek modem root does not read: its log comes through Shizuku.
    val mediatekLogOffered = mediatekModem && (services.modem.mediatekLogHere || services.modem.motoLogHere) && (modemState.source?.rooted != true || services.modem.readsWithoutRoot)
    // Raw diagnostics: on a Qualcomm or a Shannon by root, or out of Samsung's logger.
    val rawOffered = rooted || samsungLogOffered && !services.modem.pixelLogHere || !qualcomm && !shannon
    val themeFade = LocalThemeFade.current
    val activity = LocalActivity.current
    // Room for the floating bar.
    val barRoom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 90.dp

    Box(
        modifier
            .fillMaxSize()
            .glassPage(colors.glassPage)
            // Consumes taps on empty space: the modem page underneath would hide the floating bar on them.
            .pointerInput(Unit) { detectTapGestures() },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .verticalScroll(rememberScrollState())
                .clearOfSides()
                .readingWidth()
                .padding(horizontal = 12.dp),
        ) {
            Text(stringResource(R.string.set_title), style = AppType.xxl, color = colors.foreground, modifier = Modifier.padding(top = 20.dp, bottom = 16.dp, start = 4.dp))

            // First, as the dot on the gear leads here.
            UpdateCard(services, Modifier.padding(bottom = 24.dp))

            Column(verticalArrangement = Arrangement.spacedBy(28.dp)) {
                SettingsGroup(stringResource(R.string.set_group_display)) {
                    StackedRow(stringResource(R.string.set_theme)) {
                        Segmented(
                            listOf(
                                Segment(ThemeMode.SYSTEM, stringResource(R.string.set_theme_system), R.drawable.ic_phone),
                                Segment(ThemeMode.LIGHT, stringResource(R.string.set_theme_light), R.drawable.ic_sun),
                                Segment(ThemeMode.DARK, stringResource(R.string.set_theme_dark), R.drawable.ic_moon),
                            ),
                            theme,
                            { picked ->
                                // A snapshot of the old screen fades out over the new theme, only on an actual change.
                                if (themeFade != null && picked != theme) themeFade.change(activity?.window) { settings.setTheme(picked) }
                                else settings.setTheme(picked)
                            },
                        )
                    }
                    StackedRow(stringResource(R.string.set_lengths)) {
                        Segmented(
                            listOf(Segment(LengthUnits.METRIC, stringResource(R.string.set_lengths_metric)), Segment(LengthUnits.IMPERIAL, stringResource(R.string.set_lengths_imperial))),
                            lengthUnits, settings.lengthUnits::set,
                        )
                    }
                    if (GlassState.supported) {
                        SwitchRow(stringResource(R.string.set_glass), stringResource(R.string.set_glass_hint), glassOn) { settings.setGlass(it) }
                    }
                    // Takes effect at the next launch.
                    SwitchRow(stringResource(R.string.set_splash), null, splashOn) { settings.splashAnimation.set(it) }
                    SwitchRow(stringResource(R.string.set_bar_button_right), stringResource(R.string.set_bar_button_right_hint), barButtonRight) { settings.barButtonRight.set(it) }
                    SwitchRow(stringResource(R.string.set_keep_screen), stringResource(R.string.set_keep_screen_hint), keepScreenOn) { settings.keepScreenOn.set(it) }
                }

                FilesSettingsGroup(services.cellFiles, services.logSweep, onShowFile, onCollected)

                // Qualcomm with root: DIAG over DCI (coexists with other diagnostic apps) or memory-device mode; a
                // change restarts the helper. Raw diagnostics in logs are off by default: logs grow many times larger.
                val family = qualcomm || shannon || mediatek || unisoc
                SettingsGroup(stringResource(R.string.nav_section_modem)) {
                    // First the ways without root, the modem's own log before the service mode: the other rows have little
                    // to act on until one of them reads.
                    AnimatedVisibility(
                        samsungLogOffered,
                        enter = expandVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(FAMILY_MS - 60)),
                        exit = shrinkVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(FAMILY_MS - 60)),
                    ) {
                        com.efira.app.ui.modem.SamsungLogRow(services.modem, settings)
                    }
                    AnimatedVisibility(
                        mediatekLogOffered,
                        enter = expandVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(FAMILY_MS - 60)),
                        exit = shrinkVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(FAMILY_MS - 60)),
                    ) {
                        com.efira.app.ui.modem.MediatekLogRow(services.modem, settings)
                    }
                    if (samsungWindowOffered) {
                        com.efira.app.ui.modem.SamsungServiceModeRow(services.modem)
                    }
                    AnimatedVisibility(
                        qualcomm && rooted,
                        enter = expandVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(FAMILY_MS - 60)),
                        exit = shrinkVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(FAMILY_MS - 60)),
                    ) {
                        StackedRow(stringResource(R.string.set_diag_mode), plain(stringResource(R.string.set_diag_mode_hint))) {
                            Segmented(
                                listOf(
                                    Segment(false, stringResource(R.string.set_diag_dci)),
                                    Segment(true, stringResource(R.string.set_diag_memory_device)),
                                ),
                                diagMemoryDevice,
                                { settings.modemDiagMemoryDevice.set(it) },
                            )
                        }
                    }
                    // Qualcomm's, MediaTek's and UNISOC's three levels, or Shannon's on / off (null): keyed on the maker, so a
                    // row that fades out keeps its own text.
                    val rawMaker = when {
                        qualcomm -> RawDiagMaker.QUALCOMM
                        mediatek -> RawDiagMaker.MEDIATEK
                        unisoc -> RawDiagMaker.UNISOC
                        else -> null
                    }
                    if (family) AnimatedVisibility(
                        rawOffered,
                        enter = expandVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(FAMILY_MS - 60)),
                        exit = shrinkVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(FAMILY_MS - 60)),
                    ) {
                        AnimatedContent(rawMaker to samsungLogOffered, transitionSpec = { fadeIn(tween(FAMILY_MS)) togetherWith fadeOut(tween(FAMILY_MS - 60)) }, label = "rawDiag") { (maker, overShizuku) ->
                            if (maker != null) {
                                var askAll by rememberSaveable { mutableStateOf(false) }
                                val hint = when (maker) {
                                    RawDiagMaker.QUALCOMM -> if (overShizuku) R.string.set_raw_diag_hint_qualcomm_log else R.string.set_raw_diag_hint
                                    RawDiagMaker.MEDIATEK -> R.string.set_raw_diag_hint_mtk
                                    RawDiagMaker.UNISOC -> R.string.set_raw_diag_hint_unisoc
                                }
                                StackedRow(stringResource(R.string.set_raw_diag), plain(stringResource(hint))) {
                                    Segmented(
                                        listOf(
                                            Segment(com.efira.app.core.RawDiag.OFF, stringResource(R.string.set_raw_diag_off)),
                                            Segment(com.efira.app.core.RawDiag.STANDARD, stringResource(R.string.set_raw_diag_standard)),
                                            Segment(com.efira.app.core.RawDiag.ALL, stringResource(R.string.set_raw_diag_all)),
                                        ),
                                        rawDiag,
                                        { if (it == com.efira.app.core.RawDiag.ALL && rawDiag != it) askAll = true else settings.modemRawDiag.set(it) },
                                    )
                                    RawDiagNote(rawDiag, maker, overShizuku)
                                }
                                if (askAll) {
                                    RawDiagAllDialog(
                                        onRecord = { settings.modemRawDiag.set(com.efira.app.core.RawDiag.ALL); askAll = false },
                                        onDismiss = { askAll = false },
                                        maker = maker,
                                        overShizuku = overShizuku,
                                    )
                                }
                            } else {
                                // Shannon gives everything at the first level already: on or off only.
                                val hint = if (overShizuku) R.string.set_raw_diag_hint_silent_log else R.string.set_raw_diag_hint_shannon
                                SwitchRow(stringResource(R.string.set_raw_diag), stringResource(hint), rawDiag != com.efira.app.core.RawDiag.OFF) {
                                    settings.modemRawDiag.set(if (it) com.efira.app.core.RawDiag.STANDARD else com.efira.app.core.RawDiag.OFF)
                                }
                            }
                        }
                    }
                    AnimatedVisibility(
                        shannon && menuPortOffered && rooted,
                        enter = expandVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeIn(tween(FAMILY_MS - 60)),
                        exit = shrinkVertically(tween(FAMILY_MS, easing = FastOutSlowInEasing)) + fadeOut(tween(FAMILY_MS - 60)),
                    ) {
                        SwitchRow(stringResource(R.string.set_menu_over_port), stringResource(R.string.set_menu_over_port_hint), menuOverPort) { settings.shannonMenuOverPort.set(it) }
                    }
                    SwitchRow(stringResource(R.string.set_location_always), stringResource(R.string.set_location_always_hint), locationAlways) { settings.locationAlways.set(it) }
                    com.efira.app.ui.modem.CarSettingsRow(settings)
                }

                com.efira.app.remotemodem.RemoteModemSettingsGroup(settings, services.modem.remoteStatus)

                SettingsGroup(stringResource(R.string.set_group_privacy)) {
                    SwitchRow(stringResource(R.string.set_hide_ids), stringResource(R.string.set_hide_ids_hint), HiddenIds.on, onChange = HiddenIds::set)
                    if (ScreenshotCover.supported) {
                        SwitchRow(stringResource(R.string.set_hide_ids_shots), stringResource(R.string.set_hide_ids_shots_hint), HiddenIds.inScreenshots, onChange = HiddenIds::setInScreenshots)
                    }
                }

                // The caption setting is the same one the screenshot preview toggles.
                SettingsGroup(stringResource(R.string.set_group_screenshots)) {
                    SwitchRow(stringResource(R.string.set_shot_button), stringResource(R.string.set_shot_button_hint), shotButton) { settings.screenshotButton.set(it) }
                    // The rest shapes only the button's shots.
                    ShotButtonRows(shotButton) {
                        SwitchRow(stringResource(R.string.set_shot_full_page), stringResource(R.string.set_shot_full_page_hint), shotFullPage) { settings.screenshotFullPage.set(it) }
                        InsetLine()
                        SwitchRow(stringResource(R.string.set_shot_trim), stringResource(R.string.set_shot_trim_hint), shotTrim) { settings.screenshotTrim.set(it) }
                        InsetLine()
                        SwitchRow(stringResource(R.string.set_shot_caption), stringResource(R.string.set_shot_caption_hint), shotCaption) { settings.screenshotCaption.set(it) }
                        InsetLine()
                        ShotPopupRows(settings)
                    }
                }

                SettingsGroup(stringResource(R.string.set_group_app)) {
                    UpdateRows(services.updater, settings)
                    BackupRow(services)
                }

                Column {
                    SettingsFooter(services, barRoom)
                    Spacer(Modifier.height(barRoom))
                }
            }
        }
    }
}

/** Rows that change with the modem family, on its one change at run time (UNISOC ruled out). */
private const val FAMILY_MS = 220
