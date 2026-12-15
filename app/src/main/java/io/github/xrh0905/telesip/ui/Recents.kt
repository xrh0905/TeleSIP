package io.github.xrh0905.telesip.ui

import android.provider.CallLog.Calls
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.xrh0905.telesip.R
import io.github.xrh0905.telesip.core.historyNumber
import io.github.xrh0905.telesip.platform.CallSource
import io.github.xrh0905.telesip.platform.RecentCall
import io.github.xrh0905.telesip.platform.RecentPage
import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date

private const val PAGE_SIZE = 50

@Composable
internal fun HistoryIcon() {
    val label = stringResource(R.string.recent_calls)
    val tint = LocalContentColor.current
    Canvas(Modifier.size(24.dp).semantics { contentDescription = label }) {
        val unit = size.minDimension / 24f
        val stroke = Stroke(1.9f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawArc(
            tint, 210f, 326f, false,
            topLeft = Offset(3.5f * unit, 3f * unit), size = Size(18f * unit, 18f * unit),
            style = stroke,
        )
        drawPath(
            Path().apply {
                moveTo(1f * unit, 8f * unit)
                lineTo(3.5f * unit, 12.5f * unit)
                lineTo(8f * unit, 10f * unit)
                moveTo(12.5f * unit, 7.5f * unit)
                lineTo(12.5f * unit, 12f * unit)
                lineTo(16f * unit, 14f * unit)
            },
            tint, style = stroke,
        )
    }
}

@Composable
internal fun RecentsPage(
    allowed: Boolean,
    onBack: () -> Unit,
    onPermission: () -> Unit,
    onAppSettings: () -> Unit,
    onSystemHistory: () -> Unit,
    onPreview: (String) -> Unit,
    load: suspend (Int) -> RecentPage,
) {
    var refresh by remember { mutableIntStateOf(0) }
    Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = 10.dp)) {
        PageHeader(stringResource(R.string.recent_calls), onBack) {
            if (allowed) {
                TextButton(onClick = { refresh++ }) { Text(stringResource(R.string.refresh_history)) }
            }
        }
        if (!allowed) {
            HistoryAccess(onPermission, onAppSettings, onSystemHistory)
        } else key(refresh) {
            // Scope all rows and in-flight reads to this page. Never save the calls in a Bundle.
            var resumed by remember { mutableStateOf(false) }
            var limit by remember { mutableIntStateOf(PAGE_SIZE) }
            var lastLimit by remember { mutableIntStateOf(0) }
            var result by remember { mutableStateOf<RecentPage?>(null) }
            var more by remember { mutableStateOf(false) }
            LifecycleResumeEffect(Unit) {
                resumed = true
                onPauseOrDispose { resumed = false }
            }
            // Resume may be delivered before the first coroutine runs. Only create the
            // effect in a resumed composition and use the same limit for its key and query.
            if (resumed) {
                val requested = limit
                LaunchedEffect(requested) {
                    val page = try {
                        load(requested)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: RuntimeException) {
                        RecentPage(unavailable = true)
                    }
                    // Stop if the provider limits its result despite accepting a larger query.
                    more = page.more && (requested == lastLimit || page.calls.size > (result?.calls?.size ?: 0))
                    lastLimit = requested
                    result = page
                }
            }
            val page = result
            when {
                page == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                page.unavailable -> HistoryAccess(null, onAppSettings, onSystemHistory)
                page.calls.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Detail(stringResource(R.string.history_empty))
                }
                else -> HistoryList(page.calls, more, onPreview) {
                    if (limit == lastLimit) limit += PAGE_SIZE
                }
            }
        }
    }
}

@Composable
private fun HistoryAccess(request: (() -> Unit)?, settings: () -> Unit, system: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(8.dp)) {
        Section {
            SectionTitle(stringResource(if (request == null) R.string.history_unavailable else R.string.call_history))
            Detail(stringResource(R.string.history_access))
            if (request != null) {
                Button(onClick = request, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.allow_history))
                }
            }
            Detail(stringResource(R.string.history_restricted))
            OutlinedButton(onClick = system, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.system_history))
                Spacer(Modifier.width(8.dp))
                Glyph(R.drawable.ic_out, size = 16.dp)
            }
            TextButton(onClick = settings, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.app_settings))
            }
        }
    }
}

private fun RecentCall.day(zone: ZoneId) = Instant.ofEpochMilli(timeMillis).atZone(zone).toLocalDate()

@Composable
private fun HistoryList(
    calls: List<RecentCall>,
    more: Boolean,
    onPreview: (String) -> Unit,
    onMore: () -> Unit,
) {
    val context = LocalContext.current
    val formatter = rememberDialFormatter()
    val locale = LocalConfiguration.current.locales[0]
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val dates = remember(locale) { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) }
    val times = remember(locale, zone, DateFormat.is24HourFormat(context)) { DateFormat.getTimeFormat(context) }
    LazyColumn(contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 24.dp)) {
        item { Detail(stringResource(R.string.history_preview)) }
        itemsIndexed(calls, key = { _, call -> call.id }) { index, call ->
            val day = call.day(zone)
            val first = day != calls.getOrNull(index - 1)?.day(zone)
            val last = day != calls.getOrNull(index + 1)?.day(zone)
            if (first) {
                val label = when (day) {
                    today -> stringResource(R.string.today)
                    today.minusDays(1) -> stringResource(R.string.yesterday)
                    else -> dates.format(day)
                }
                Text(
                    label,
                    modifier = Modifier.padding(top = 20.dp, bottom = 8.dp, start = 4.dp).semantics { heading() },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            val top = if (first) 22.dp else 4.dp
            val bottom = if (last) 22.dp else 4.dp
            Surface(
                modifier = Modifier.padding(bottom = 2.dp),
                shape = RoundedCornerShape(top, top, bottom, bottom),
            ) {
                HistoryRow(call, times.format(Date(call.timeMillis)), formatter, onPreview)
            }
        }
        if (more) item {
            LaunchedEffect(calls.size) { onMore() }
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            }
        }
    }
}

@StringRes
private fun resultLabel(type: Int) = when (type) {
    Calls.INCOMING_TYPE -> R.string.call_answered
    Calls.OUTGOING_TYPE -> R.string.call_outgoing
    Calls.MISSED_TYPE -> R.string.call_missed
    Calls.REJECTED_TYPE -> R.string.call_rejected
    Calls.BLOCKED_TYPE -> R.string.call_blocked
    Calls.ANSWERED_EXTERNALLY_TYPE -> R.string.call_elsewhere
    Calls.VOICEMAIL_TYPE -> R.string.voicemail
    else -> R.string.call_unknown
}

@Composable
private fun HistoryRow(call: RecentCall, time: String, formatter: DialFormatter?, onPreview: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val number = remember(call.number) { historyNumber(call.number) }
    val display = remember(number, formatter) { number?.let { formatter?.format(it) ?: it } }
    // A private presentation must not expose a cached caller name either.
    val name = remember(call.name, number) {
        call.name?.takeIf { number != null && it.isNotBlank() && historyNumber(it) != number }
    }
    val source = stringResource(
        when (call.source) {
            CallSource.TELESIP -> R.string.app_name
            CallSource.SIM -> R.string.sim_line
            CallSource.OTHER -> R.string.other_line
        },
    )
    val line = call.line?.takeIf { it.isNotBlank() && it != source }
    val label = if (line == null) source else stringResource(R.string.history_line, source, line)
    val missed = call.type == Calls.MISSED_TYPE || call.type == Calls.REJECTED_TYPE || call.type == Calls.BLOCKED_TYPE
    val tint = if (missed) colors.error else colors.primary
    val link = if (number == null) Modifier else Modifier.clickable(
        role = Role.Button,
        onClickLabel = stringResource(R.string.preview_in_dialer),
    ) { onPreview(number) }
    Row(
        Modifier.fillMaxWidth().then(link).padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(38.dp).background(if (missed) colors.errorContainer else colors.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (call.type == Calls.VOICEMAIL_TYPE) {
                Glyph(R.drawable.ic_voicemail, size = 21.dp, tint = tint)
            } else {
                Box(Modifier.rotate(45f)) {
                    val arrow = if (call.type == Calls.OUTGOING_TYPE) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down
                    Glyph(arrow, size = 20.dp, tint = tint)
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    name ?: display ?: stringResource(R.string.number_private),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(time, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            }
            if (name != null && display != null) {
                Text(
                    display,
                    style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(resultLabel(call.type)), color = tint, style = MaterialTheme.typography.labelMedium)
                Text(
                    DateUtils.formatElapsedTime(call.durationSeconds.coerceAtLeast(0)),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    label,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.End,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
