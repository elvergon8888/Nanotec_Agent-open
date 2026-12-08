package com.nanotec.app.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.nanotec.app.theme.NanotecText
import com.nanotec.app.theme.NanotecTheme

/** Icono Material Symbols (vector drawable). */
@Composable
fun NIcon(
    @DrawableRes id: Int,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    size: Dp = 20.dp,
    contentDescription: String? = null
) {
    Icon(painter = painterResource(id), contentDescription = contentDescription, modifier = modifier.size(size), tint = tint)
}

enum class Tone { Neutral, Primary, Success, Warning, Error, Tertiary }

/** (fondo, texto) de un tono semántico, tomados del sistema de diseño. */
@Composable
fun toneColors(tone: Tone): Pair<Color, Color> {
    val cs = MaterialTheme.colorScheme
    val x = NanotecTheme.extra
    return when (tone) {
        Tone.Neutral -> cs.surfaceContainerHighest to cs.onSurfaceVariant
        Tone.Primary -> cs.primary.copy(alpha = 0.16f) to cs.primary
        Tone.Success -> x.successContainer to x.onSuccessContainer
        Tone.Warning -> x.warningContainer to x.onWarningContainer
        Tone.Error -> cs.errorContainer to cs.onErrorContainer
        Tone.Tertiary -> cs.tertiary.copy(alpha = 0.16f) to cs.tertiary
    }
}

/** Etiqueta rectangular (rounded-sm) para capacidades y transportes. */
@Composable
fun Tag(text: String, tone: Tone = Tone.Neutral, mono: Boolean = false, modifier: Modifier = Modifier) {
    val (bg, fg) = toneColors(tone)
    Text(
        text,
        modifier = modifier.clip(RoundedCornerShape(4.dp)).background(bg).padding(horizontal = 6.dp, vertical = 2.dp),
        color = fg,
        style = if (mono) NanotecText.monoSm else MaterialTheme.typography.labelSmall
    )
}

/** Píldora de estado (rounded-full) con punto opcional. */
@Composable
fun StatusPill(text: String, tone: Tone, dot: Boolean = true, modifier: Modifier = Modifier) {
    val (bg, fg) = toneColors(tone)
    Row(
        modifier = modifier.clip(CircleShape).background(bg).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (dot) Box(Modifier.size(6.dp).clip(CircleShape).background(fg))
        Text(text, color = fg, style = MaterialTheme.typography.labelMedium)
    }
}

/** Tarjeta: surface-container, esquinas 16 dp y borde hairline outline-variant (sin sombras). */
@Composable
fun NanotecCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    container: Color = MaterialTheme.colorScheme.surfaceContainer,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val body: @Composable () -> Unit = {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
    if (onClick != null) {
        Surface(onClick = onClick, modifier = modifier.fillMaxWidth(), shape = shape, color = container, border = BorderStroke(1.dp, borderColor)) { body() }
    } else {
        Surface(modifier = modifier.fillMaxWidth(), shape = shape, color = container, border = BorderStroke(1.dp, borderColor)) { body() }
    }
}

/** Barra superior: título (Red Hat Text) + subtítulo mono, sobre surface-container-high. */
@Composable
fun NanotecTopBar(
    title: String,
    subtitle: String? = null,
    leading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                leading?.invoke()
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.headlineMedium, maxLines = 1)
                    if (subtitle != null) {
                        Text(subtitle, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                actions()
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

/** Botón tonal pequeño con icono (button-with-icon). */
@Composable
fun IconTextButton(@DrawableRes icon: Int, text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    FilledTonalButton(
        onClick = onClick, enabled = enabled, modifier = modifier,
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
    ) {
        NIcon(icon, size = 18.dp)
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun SectionTitle(title: String, trailing: String? = null, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        if (trailing != null) Text(trailing, style = NanotecText.monoSm, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Banner de error comprensible con botón de cierre. */
@Composable
fun ErrorBanner(text: String, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)).padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        NIcon(com.nanotec.app.R.drawable.ic_error, tint = MaterialTheme.colorScheme.error)
        Spacer(Modifier.width(8.dp))
        Text(text, color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        TextButton(onClick = onDismiss) { Text("Cerrar") }
    }
}
