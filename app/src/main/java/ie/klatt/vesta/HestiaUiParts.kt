package ie.klatt.vesta

import android.icu.number.NumberFormatter
import android.icu.number.Precision
import android.icu.text.DateFormat
import android.icu.util.Currency
import android.text.format.DateFormat.is24HourFormat
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.util.Date
import java.util.Locale

/** The card Vesta for iOS draws around each part of a screen. */
@Composable
internal fun HestiaCard(
    modifier: Modifier = Modifier,
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(8.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = verticalArrangement, content = content)
    }
}

/** Material's text button, with a label that is readable in the light theme. */
@Composable
internal fun HestiaTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.accentText),
    contentPadding: PaddingValues = ButtonDefaults.TextButtonContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    TextButton(onClick, modifier, enabled, colors = colors, contentPadding = contentPadding, content = content)
}

/** Text field colours whose focused label is readable in the light theme. */
@Composable
internal fun hestiaTextFieldColors(): TextFieldColors =
    OutlinedTextFieldDefaults.colors(focusedLabelColor = MaterialTheme.colorScheme.accentText)

/** A message with an icon in the secondary colour, as iOS shows one. It is read out when it appears. */
@Composable
internal fun HestiaNotice(
    @StringRes message: Int,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int = R.drawable.ic_home_error,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    HestiaNotice(stringResource(message), modifier, icon, color)
}

@Composable
internal fun HestiaNotice(
    text: String,
    modifier: Modifier = Modifier,
    @DrawableRes icon: Int = R.drawable.ic_home_error,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    CompositionLocalProvider(LocalContentColor provides color) {
        Row(
            modifier = modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(icon), contentDescription = null)
            Text(text, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}

/** Marks a row that opens another screen. */
@Composable
internal fun HestiaChevron() {
    Icon(
        painterResource(R.drawable.ic_chevron_end),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun HestiaBackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(painterResource(R.drawable.ic_back), stringResource(R.string.hestia_back))
    }
}

@Composable
internal fun rememberAlarmTimeFormat(): (Double) -> String {
    val locale = LocalLocale.current.platformLocale
    val is24Hour = is24HourFormat(LocalContext.current)
    return remember(locale, is24Hour) { alarmTimeFormat(locale, is24Hour) }
}

/** Day, month and time without the year, as iOS shows alarm times, with the clock the user chose in the system. */
internal fun alarmTimeFormat(locale: Locale, is24Hour: Boolean): (Double) -> String {
    val format = DateFormat.getInstanceForSkeleton(if (is24Hour) "MMMdHm" else "MMMdhm", locale)
    return { seconds -> format.format(Date((seconds * 1_000).toLong())) }
}

/** A day that can be months away, so with its year, as iOS shows it. */
@Composable
internal fun rememberAlarmDateFormat(): (Double) -> String {
    val locale = LocalLocale.current.platformLocale
    return remember(locale) {
        val format = DateFormat.getInstanceForSkeleton("yMMMd", locale)
        return@remember { seconds: Double -> format.format(Date((seconds * 1_000).toLong())) }
    }
}

/** Hestia keeps receipt amounts with up to four decimals. */
private const val ReceiptMoneyDecimals = 4

/**
 * Money as iOS writes it. ICU's own formatter separates a currency code from the digits (`PLN 49.99`);
 * java.text does not. Null when the code is not a currency.
 *
 * @param exact also shows decimals that the currency doesn't have, up to the four that hestia keeps.
 * @param plus also puts a sign before an amount above zero.
 */
internal fun hestiaMoneyFormat(
    locale: Locale,
    code: String,
    exact: Boolean = false,
    plus: Boolean = false,
): ((BigDecimal) -> String)? {
    // java.util.Currency knows the ISO codes; ICU accepts any three letters.
    val digits = runCatching { java.util.Currency.getInstance(code) }.getOrNull()?.defaultFractionDigits ?: return null
    if (digits < 0) return { "${it.toPlainString()} $code" }
    // NumberFormat drops the currency for locales with Roman or Chinese numerals; this formatter keeps it.
    val format = NumberFormatter.withLocale(locale)
        .unit(Currency.getInstance(code))
        .precision(Precision.minMaxFraction(digits, if (exact) maxOf(digits, ReceiptMoneyDecimals) else digits))
        .sign(if (plus) NumberFormatter.SignDisplay.ALWAYS else NumberFormatter.SignDisplay.AUTO)
    return { format.format(it).toString() }
}

/** Two buttons of the same width side by side, or one below the other if a label doesn't fit into half of the width. */
@Composable
internal fun ButtonPair(buttons: @Composable () -> Unit) {
    Layout(buttons, Modifier.fillMaxWidth()) { measurables, constraints ->
        val gap = 8.dp.roundToPx()
        val half = (constraints.maxWidth - gap) / 2
        val sideBySide = measurables.all { it.maxIntrinsicWidth(Constraints.Infinity) <= half }
        val width = if (sideBySide) half else constraints.maxWidth
        val placeables = measurables.map { it.measure(Constraints.fixedWidth(width)) }
        val height = if (sideBySide) placeables.maxOf { it.height } else placeables.sumOf { it.height } + gap * (placeables.size - 1)
        layout(constraints.maxWidth, height) {
            var x = 0
            var y = 0
            placeables.forEach {
                it.placeRelative(x, y)
                if (sideBySide) x += width + gap else y += it.height + gap
            }
        }
    }
}
