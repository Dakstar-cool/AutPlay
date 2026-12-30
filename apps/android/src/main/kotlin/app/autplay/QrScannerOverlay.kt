package app.autplay

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.autplay.ui.AutPlaySystemBarIconAppearance
import app.autplay.ui.AutPlayTokens

/** The calling flow owns validation and enrollment. This value only selects camera guidance. */
internal enum class QrScanPurpose(@StringRes val title: Int, @StringRes val help: Int) {
    Generic(R.string.qr_generic_title, R.string.qr_scan_hint),
    Phone(R.string.qr_phone_title, R.string.qr_phone_help),
    Server(R.string.qr_server_title, R.string.qr_server_help),
    DeviceInvitation(R.string.qr_device_title, R.string.qr_device_help),
    AccountInvitation(R.string.qr_invite_title, R.string.qr_invite_help),
}

@Composable
internal fun QrScannerOverlay(
    @StringRes hintRes: Int,
    purpose: QrScanPurpose = QrScanPurpose.Generic,
    onCameraSettings: (() -> Unit)? = null,
    onCancel: () -> Unit,
) = QrScannerOverlay(hintRes, purpose, onCameraSettings, null, onCancel)

@Composable
internal fun QrScannerOverlay(
    @StringRes hintRes: Int,
    purpose: QrScanPurpose,
    onCameraSettings: (() -> Unit)?,
    onRescan: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    AutPlaySystemBarIconAppearance(useDarkStatusBarIcons = false, useDarkNavigationBarIcons = false)
    // Keep the surroundings dark even in light mode, regardless of the live camera image.
    val cameraColors = AutPlayTokens.colors.miniPlayerScheme
    val shade = cameraColors.background.copy(alpha = .76f)
    val scanning = hintRes == R.string.qr_scan_hint
    val help = stringResource(if (scanning) purpose.help else hintRes)
    MaterialTheme(colorScheme = cameraColors) {
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
            val landscape = maxWidth > maxHeight
            val header: @Composable () -> Unit = {
                Column(
                    Modifier.widthIn(max = 440.dp).padding(horizontal = 24.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val icon = when (purpose) {
                        QrScanPurpose.Phone -> R.drawable.ic_autplay_mobile
                        QrScanPurpose.Server -> R.drawable.ic_autplay_server
                        else -> R.drawable.ic_autplay_scan
                    }
                    Icon(painterResource(icon), null, Modifier.size(36.dp), cameraColors.primary)
                    Text(stringResource(purpose.title), style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center, color = cameraColors.onSurface, modifier = Modifier.semantics { heading() })
                    Text(help, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                        color = cameraColors.onSurface, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
            }
            val controls: @Composable () -> Unit = {
                Column(
                    Modifier.widthIn(max = 360.dp).padding(horizontal = 24.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    if (scanning) Text(stringResource(R.string.qr_align), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium, color = cameraColors.onSurfaceVariant)
                    if (hintRes == R.string.qr_scan_camera_permission_required && onCameraSettings != null) {
                        Button(onClick = onCameraSettings, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text(stringResource(R.string.qr_settings))
                        }
                    }
                    if (onRescan != null && (hintRes == R.string.account_start_use_phone_qr ||
                            hintRes == R.string.account_start_use_server_qr)) {
                        Button(onClick = onRescan, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                            Text(stringResource(R.string.account_start_rescan))
                        }
                    }
                    FilledTonalButton(onClick = onCancel, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text(stringResource(R.string.qr_scan_cancel))
                    }
                }
            }
            if (!scanning || landscape) {
                Row(Modifier.fillMaxSize()) {
                    if (scanning) ScanFrame(Modifier.weight(1f).fillMaxSize(), shade, cameraColors.primary)
                    Column(
                        Modifier.weight(1f).fillMaxSize().background(shade).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        header()
                        controls()
                    }
                }
            } else {
                val frameHeight = minOf(maxWidth, maxHeight * .44f, 404.dp)
                Column(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.weight(1.2f).fillMaxWidth().background(shade).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) { header() }
                    ScanFrame(Modifier.fillMaxWidth().height(frameHeight), shade, cameraColors.primary)
                    Column(
                        Modifier.weight(1f).fillMaxWidth().background(shade).verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) { controls() }
                }
            }
        }
    }
}

/** A positioning aid. The existing decoder still reads the full frame. */
@Composable
private fun ScanFrame(modifier: Modifier, shade: Color, accent: Color) {
    Canvas(modifier.testTag("qr-scan-frame")) {
        val side = size.minDimension * .86f
        val radius = minOf(24.dp.toPx(), side / 8)
        val rect = Rect(center, side / 2)
        val window = Path().apply { addRoundRect(RoundRect(rect, CornerRadius(radius))) }
        clipPath(window, clipOp = ClipOp.Difference) { drawRect(shade) }
        drawPath(window, Color.White.copy(alpha = .32f), style = Stroke(1.dp.toPx()))
        val corner = Path().apply {
            moveTo(rect.left, rect.top + side * .17f)
            lineTo(rect.left, rect.top + radius)
            arcTo(Rect(rect.left, rect.top, rect.left + 2 * radius, rect.top + 2 * radius), 180f, 90f, false)
            lineTo(rect.left + side * .17f, rect.top)
        }
        repeat(4) { turn ->
            rotate(turn * 90f) {
                drawPath(corner, Color.Black.copy(alpha = .35f), style = Stroke(7.dp.toPx(), cap = StrokeCap.Round))
                drawPath(corner, accent, style = Stroke(4.dp.toPx(), cap = StrokeCap.Round))
            }
        }
    }
}
