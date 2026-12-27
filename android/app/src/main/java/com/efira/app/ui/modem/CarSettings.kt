package com.efira.app.ui.modem

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.settings.CardRows
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.SwitchRow
import com.efira.app.ui.settings.plain
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** What Car mode shows and does: a row naming what is off, over a sheet of switches. */
@Composable
internal fun CarSettingsRow(settings: Settings, title: String = stringResource(R.string.car_title)) {
    val colors = appColors
    val both by settings.carBothSims.state.collectAsStateWithLifecycle()
    val bands by settings.carBands.state.collectAsStateWithLifecycle()
    val station by settings.carStation.state.collectAsStateWithLifecycle()
    val courseUp by settings.carCourseUp.state.collectAsStateWithLifecycle()
    val voice by settings.carVoice.state.collectAsStateWithLifecycle()
    val mark by settings.carMark.state.collectAsStateWithLifecycle()
    val summary by settings.carSummary.state.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }

    val off = listOfNotNull(
        stringResource(R.string.car_set_both).takeUnless { both },
        stringResource(R.string.car_set_bands).takeUnless { bands },
        stringResource(R.string.car_set_station).takeUnless { station },
        stringResource(R.string.car_set_course).takeUnless { courseUp },
        stringResource(R.string.car_voice).takeUnless { voice },
        stringResource(R.string.car_set_mark).takeUnless { mark },
        stringResource(R.string.car_set_summary).takeUnless { summary },
    )
    SettingsRow(
        title,
        plain(if (off.isEmpty()) stringResource(R.string.car_set_all_on) else stringResource(R.string.car_set_off, off.joinToString(", "))),
        onClick = { open = true },
        trailing = { AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 15.dp) },
    )

    GlassModalSheet(open, { open = false }, cornerRadius = 14.dp) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp)) {
            Text(stringResource(R.string.car_title), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground)
            Text(stringResource(R.string.car_set_row), style = AppType.xs, color = colors.mutedForeground)
        }
        Hairline(colors.border)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(12.dp)) {
            CardRows {
                SwitchRow(stringResource(R.string.car_set_both), stringResource(R.string.car_set_both_hint), both) { settings.carBothSims.set(it) }
                SwitchRow(stringResource(R.string.car_set_bands), null, bands) { settings.carBands.set(it) }
                SwitchRow(stringResource(R.string.car_set_station), stringResource(R.string.car_set_station_hint), station) { settings.carStation.set(it) }
                SwitchRow(stringResource(R.string.car_set_course), stringResource(R.string.car_set_course_hint), courseUp) { settings.carCourseUp.set(it) }
                SwitchRow(stringResource(R.string.car_voice), stringResource(R.string.car_set_voice_hint), voice) { settings.carVoice.set(it) }
                SwitchRow(stringResource(R.string.car_set_mark), stringResource(R.string.car_set_mark_hint), mark) { settings.carMark.set(it) }
                SwitchRow(stringResource(R.string.car_set_summary), stringResource(R.string.car_set_summary_hint), summary) { settings.carSummary.set(it) }
            }
        }
    }
}
