package com.corejbh.zerowallet.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.zerowallet.ui.components.BoltMark
import com.corejbh.zerowallet.ui.theme.Grad
import com.corejbh.zerowallet.ui.theme.Pal

/**
 * The launch screen: the bolt on its own badge, over the navy canvas and one cobalt aura, with
 * the name and the one line that says what the wallet is.
 *
 * It is an overlay, never a gate: the wallet window behind it has already started composing when
 * this draws, so the node loads while it is on screen. [WalletApp] fades it in and out and takes
 * it away after about a second. No grid, no scanline - the depth is the mark's own glow.
 */
@Composable
fun SplashScreen(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxSize()
            .background(Grad.canvas)
            .drawBehind {
                // One soft aura behind the badge, centred on the mark rather than at a guessed
                // fraction of the screen, so the glow sits under the bolt on every screen shape.
                val center = Offset(size.width / 2f, size.height * 0.36f)
                val radius = size.minDimension * 0.95f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Pal.Accent.copy(alpha = 0.22f),
                            Pal.AccentBright.copy(alpha = 0.07f),
                            Pal.AccentBright.copy(alpha = 0f)
                        ),
                        center = center,
                        radius = radius
                    ),
                    radius = radius,
                    center = center
                )
            }
    ) {
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            val badgeShape = RoundedCornerShape(28.dp)
            Box(
                modifier = Modifier
                    .size(108.dp)
                    .clip(badgeShape)
                    .background(Grad.glass())
                    .border(1.dp, Pal.Border, badgeShape)
                    .drawBehind {
                        val inset = 20.dp.toPx()
                        val y = 1.dp.toPx()
                        drawLine(
                            brush = Grad.rim(),
                            start = Offset(inset, y),
                            end = Offset(size.width - inset, y),
                            strokeWidth = 1.dp.toPx()
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                BoltMark(Modifier.size(54.dp))
            }

            Spacer(Modifier.height(34.dp))

            // Wide tracking is the name's whole look here; the padding on the start edge puts
            // the letters back on the centre line that the trailing space pushes them off.
            Text(
                text = "ZEROWALLET",
                color = Pal.TextPrimary,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 9.sp,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(start = 9.dp)
            )

            Spacer(Modifier.height(14.dp))

            Text(
                text = "On-Device Lightning & Bitcoin Wallet",
                color = Pal.TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                letterSpacing = 1.6.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

/** How long the splash stays up before the wallet fades in underneath. */
const val SPLASH_VISIBLE_MILLIS = 800L

/** The fade in, and the fade out that follows [SPLASH_VISIBLE_MILLIS]. */
const val SPLASH_FADE_IN_MILLIS = 240

/** Fade out is slower than the fade in so the wallet arrives rather than appears. */
const val SPLASH_FADE_OUT_MILLIS = 300

/**
 * The splash as the wallet shows it: faded in, held for a moment, faded out over whatever the
 * wallet has already put on screen behind it. It is an overlay rather than a screen, so a node
 * start, a Keystore prompt and the first frame all happen while it is up.
 */
@Composable
fun SplashOverlay(visible: Boolean) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(animationSpec = tween(SPLASH_FADE_IN_MILLIS)),
        exit = fadeOut(animationSpec = tween(SPLASH_FADE_OUT_MILLIS))
    ) {
        SplashScreen()
    }
}
