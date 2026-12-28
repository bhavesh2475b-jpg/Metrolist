/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Visual style inspired by Spicy Lyrics (https://github.com/Spikerko/spicy-lyrics, AGPL-3.0).
 * Spring and Bloom animations implemented cleanly on top of Metrolist's word layout pipeline.
 */

package com.metrolist.shared.ui.components.lyrics.words

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import com.metrolist.shared.model.WordTimestamp
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.components.lyrics.LYRICS_LINE_HORIZONTAL_PADDING
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal const val SPICY_STYLE_SPRING = "SPRING"
internal const val SPICY_STYLE_BLOOM = "BLOOM"

private val SpicyGlowFillBrush = SolidColor(Color.White.copy(alpha = 0f))

// Spring physics constants modeled after Spicy Lyrics' Spring and Bloom visual styles.
private const val SPRING_Y_DAMPING = 0.36f
private const val SPRING_Y_FREQ = 1.68f
private const val SPRING_SCALE_DAMPING = 0.58f
private const val SPRING_SCALE_FREQ = 1.02f
private const val SPRING_GLOW_DAMPING = 0.52f
private const val SPRING_GLOW_FREQ = 1.24f
private const val SPRING_LIFT_PEAK_EM = -0.118f
private const val SPRING_IDLE_Y_EM = 0.028f
private const val SPRING_SWIPE_EDGE = 0.28f
private const val SPRING_GLOW_ALPHA = 0.86f
private const val SPRING_PEAK_SCALE = 1.078f
private const val SPRING_EMPHASIS_SCALE = 1.165f
private const val SPRING_TILT_DEG = 2.4f

private const val BLOOM_Y_DAMPING = 0.46f
private const val BLOOM_Y_FREQ = 1.28f
private const val BLOOM_SCALE_DAMPING = 0.72f
private const val BLOOM_SCALE_FREQ = 0.98f
private const val BLOOM_LIFT_PEAK_EM = -0.084f
private const val BLOOM_IDLE_Y_EM = 0.022f
private const val BLOOM_SWIPE_EDGE = 0.48f
private const val BLOOM_GLOW_ALPHA = 0.52f
private const val BLOOM_PEAK_SCALE = 1.055f
private const val BLOOM_EMPHASIS_SCALE = 1.11f
private const val BLOOM_TILT_DEG = 1.2f

private const val EMPHASIS_MIN_MS = 420f
private const val BREATHE_MIN_MS = 620f
private const val LETTER_WAVE_MIN_MS = 140f
private const val GLOW_HOLD_MIN_MS = 220f
private const val GLOW_MAX_DURATION_MS = 2100f
private const val SPRING_SETTLE_MS = 860f
private const val FINISH_MS = 190f
private const val FADE_OUT_MS = 460f
private const val LINE_SYNC_FADE_MS = 280f
private const val LETTER_WAVE_SPREAD = 0.58f
private const val LETTER_WAVE_SHORT_SPREAD = 0.42f

private const val KIND_NONE = 0
private const val KIND_LETTER = 1
private const val KIND_WORD = 2

private fun isMixedDirectionWord(text: String): Boolean = isRtlText(text) && text.any { it.isLetterOrDigit() && !isRtlText(it.toString()) }

/**
 * Closed-form underdamped harmonic oscillator starting at 0, overshooting past 1, and settling at 1.
 * Being a pure function of elapsed time keeps animations seek-safe and frame-rate independent.
 */
private fun dampedSpring(
    elapsedSec: Float,
    damping: Float,
    frequency: Float,
): Float {
    if (elapsedSec <= 0f || !elapsedSec.isFinite()) return 0f
    val zeta = damping.coerceIn(0.05f, 0.98f)
    val omega = (2.0 * PI * frequency).toFloat()
    val omegaD = omega * sqrt((1f - zeta * zeta).coerceAtLeast(0.001f))
    val decay = exp((-zeta * omega * elapsedSec).coerceAtLeast(-20f))
    return 1f - decay * (cos(omegaD * elapsedSec) + (zeta * omega / omegaD) * sin(omegaD * elapsedSec))
}

/** Smooth trapezoidal glow intensity envelope matching Spicy Lyrics' [0:0, 0.15:1, 0.60:1, 1:0] range. */
private fun spicyGlowEnvelope(progress: Float): Float =
    when {
        progress <= 0f || progress >= 1f -> 0f
        progress < 0.15f -> progress / 0.15f
        progress <= 0.60f -> 1f
        else -> (1f - (progress - 0.60f) / 0.40f).coerceIn(0f, 1f)
    }

private class SpicyShadowCache {
    private var lastColor = Color.Unspecified
    private var lastBlurBucket = -1
    private var cached: Shadow = LyricsClearShadow

    fun get(
        color: Color,
        blurPx: Float,
    ): Shadow {
        val bucket = (blurPx * 2f).roundToInt().coerceAtLeast(0)
        if (color == lastColor && bucket == lastBlurBucket) return cached
        lastColor = color
        lastBlurBucket = bucket
        cached = Shadow(color = color, offset = Offset.Zero, blurRadius = bucket * 0.5f)
        return cached
    }
}

private class SpicyClusterStatics(
    n: Int,
) {
    val kind = IntArray(n)
    val startMs = FloatArray(n)
    val endMs = FloatArray(n)
    val durMs = FloatArray(n)
    val letterDelayMs = FloatArray(n)
    val tiltSign = FloatArray(n)
    val emphasise = BooleanArray(n)
    val breathe = BooleanArray(n)
    val hasGlow = BooleanArray(n)
    val glowDurMs = FloatArray(n)
    val lineSynced = BooleanArray(n)
    val widths = FloatArray(n)
    val heights = FloatArray(n)
    val pivotYs = FloatArray(n)
    var hasAnyGlow = false
    var lineStartMs = Long.MAX_VALUE
    var lineEndMs = 0L
    var fxEndMs = 0L
}

private class SpicyRuntime {
    var hadActive = false
    var lastPos = 0L
    var exitPos = -1L
    var exitWall = -1L
}

private fun buildSpicyStatics(
    clusters: List<VisualCluster>,
    alignedSyllables: List<AlignedSyllable>,
    formattedMainText: String,
): SpicyClusterStatics {
    val n = clusters.size
    val out = SpicyClusterStatics(n)

    val countBySyl = IntArray(alignedSyllables.size)
    for (i in 0 until n) {
        val vc = clusters[i]
        out.widths[i] = vc.width
        val h =
            vc.subLayout.size.height
                .toFloat()
        out.heights[i] = h
        out.pivotYs[i] = h * 0.66f
        val s = vc.syllableIndex
        val safeStart = vc.start.coerceIn(0, formattedMainText.length)
        val safeEnd = vc.end.coerceIn(safeStart, formattedMainText.length)
        if (s < 0 || s >= alignedSyllables.size || formattedMainText.substring(safeStart, safeEnd).isBlank()) {
            out.kind[i] = KIND_NONE
            continue
        }
        if (vc.isHeavy && vc.isJoiningScript) {
            out.kind[i] = KIND_WORD
        } else {
            out.kind[i] = KIND_LETTER
            countBySyl[s]++
        }
    }

    val runningBySyl = IntArray(alignedSyllables.size)
    for (i in 0 until n) {
        val kind = out.kind[i]
        if (kind == KIND_NONE) continue
        val vc = clusters[i]
        val first = alignedSyllables[vc.syllableIndex].syllable
        val lastIdx =
            if (vc.lastSyllableIndex in vc.syllableIndex..alignedSyllables.lastIndex) {
                vc.lastSyllableIndex
            } else {
                vc.syllableIndex
            }
        val last = alignedSyllables[lastIdx].syllable

        val startMs = (first.startTime * 1000.0).toFloat()
        val rawEndMs = (last.endTime * 1000.0).toFloat()
        val durMs = max(100f, rawEndMs - startMs)
        val endMs = startMs + durMs

        out.startMs[i] = startMs
        out.endMs[i] = endMs
        out.durMs[i] = durMs
        out.lineSynced[i] = first.isLineTimed

        if (kind == KIND_LETTER) {
            val idxInSyl = runningBySyl[vc.syllableIndex]++
            val count = max(1, countBySyl[vc.syllableIndex])
            out.letterDelayMs[i] =
                if (count > 1 && durMs >= LETTER_WAVE_MIN_MS) {
                    val spread = if (durMs >= EMPHASIS_MIN_MS) LETTER_WAVE_SPREAD else LETTER_WAVE_SHORT_SPREAD
                    val maxSpreadMs = if (durMs >= EMPHASIS_MIN_MS) 540f else 320f
                    (idxInSyl.toFloat() / (count - 1).toFloat()) * min(durMs * spread, maxSpreadMs)
                } else {
                    0f
                }
            out.tiltSign[i] = if (idxInSyl % 2 == 0) -1f else 1f
        } else {
            out.tiltSign[i] = if (i % 2 == 0) -0.55f else 0.55f
        }

        val isEmphasised = !first.isLineTimed && durMs >= EMPHASIS_MIN_MS
        out.emphasise[i] = isEmphasised
        out.breathe[i] = !first.isLineTimed && durMs >= BREATHE_MIN_MS

        val eligibleForGlow = !first.isLineTimed && durMs >= GLOW_HOLD_MIN_MS
        out.hasGlow[i] = eligibleForGlow
        if (eligibleForGlow) {
            out.glowDurMs[i] = (durMs * 1.38f).coerceIn(GLOW_HOLD_MIN_MS, GLOW_MAX_DURATION_MS)
            out.hasAnyGlow = true
        }

        out.lineStartMs = min(out.lineStartMs, startMs.toLong())
        out.lineEndMs = max(out.lineEndMs, endMs.toLong())
        out.fxEndMs =
            max(
                out.fxEndMs,
                (startMs + out.letterDelayMs[i] + max(SPRING_SETTLE_MS, out.glowDurMs[i])).toLong(),
            )
    }

    return out
}

@Composable
internal fun SpicyWordAnimation(
    mainText: String,
    words: List<WordTimestamp>,
    isActiveLine: Boolean,
    positionProvider: () -> Long,
    adjustedEndTimeMs: Long?,
    lyricStyle: TextStyle,
    lineColor: () -> Color,
    expressiveAccent: Color,
    focusedAlpha: () -> Float,
    alignment: TextAlign,
    textMeasurer: TextMeasurer,
    isPlaying: Boolean = true,
    romanizedWords: List<WordTimestamp>? = null,
    romanizedText: String? = null,
    showSyllableRomanization: Boolean = false,
) {
    val latestPosition by rememberUpdatedState(positionProvider)
    val density = LocalDensity.current
    val fontSizePx = remember(lyricStyle, density) { with(density) { lyricStyle.fontSize.toPx() }.coerceAtLeast(1f) }
    val gradientWidth = fontSizePx * 0.45f
    val extraPaddingPx = minOf(fontSizePx * 0.45f, with(density) { LYRICS_LINE_HORIZONTAL_PADDING.toPx() })
    val isBloom = Settings.shared.spicyLyricsStyle.equals(SPICY_STYLE_BLOOM, ignoreCase = true)
    val glowIntensity = Settings.shared.spicyLyricsGlowIntensity.coerceIn(0f, 1.5f)
    val inactiveScale = Settings.shared.spicyLyricsInactiveScale.coerceIn(0.85f, 1.0f)

    var frameWallTimeMs by remember { mutableLongStateOf(0L) }
    val runtime = remember(mainText, words) { SpicyRuntime() }
    val animationVisibility = rememberLyricsAnimationVisibility()
    LaunchedEffect(isActiveLine, isPlaying, animationVisibility) {
        val animating = {
            if (isActiveLine) {
                isPlaying
            } else {
                runtime.hadActive
            }
        }
        if (animating()) {
            animateLyricsFrames(animationVisibility, shouldAnimate = animating) { frameWallTimeMs = it }
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val widthPx = constraints.maxWidth
        if (widthPx <= 0) return@BoxWithConstraints

        val lineLayout =
            rememberWordLineLayout(
                mainText = mainText,
                words = words,
                romanizedWords = romanizedWords,
                romanizedText = romanizedText,
                showSyllableRomanization = showSyllableRomanization,
                lyricStyle = lyricStyle,
                textMeasurer = textMeasurer,
                widthPx = widthPx,
                expressiveAccent = expressiveAccent,
                fontSizePx = fontSizePx,
                alignment = alignment,
            )
        val formattedMainText = lineLayout.formattedMainText
        val textLayoutResult = lineLayout.textLayoutResult
        val lineCount = lineLayout.metrics.lineCount
        val lineLefts = lineLayout.metrics.lineLefts
        val lineRights = lineLayout.metrics.lineRights
        val lineStarts = lineLayout.metrics.lineStarts
        val lineWidths = lineLayout.metrics.lineWidths
        val totalWidth = lineLayout.metrics.totalWidth
        val lineIsRtl = lineLayout.metrics.lineIsRtl
        val lineBaselines = lineLayout.metrics.lineBaselines
        val lineBottoms = lineLayout.metrics.lineBottoms
        val alignedSyllables = lineLayout.alignedSyllables
        val romanClusters = lineLayout.romanClusters
        val hasSyllableRomanization = lineLayout.hasSyllableRomanization
        val lineExtraHeight = lineLayout.lineExtraHeight
        val reconstructedWords = lineLayout.reconstructedWords
        val charXMap = lineLayout.charPositionMaps.charXMap
        val romanStartShift = lineLayout.charPositionMaps.romanStartShift

        val sylBounds =
            remember(alignedSyllables, charXMap, textLayoutResult, formattedMainText) {
                buildSyllableBounds(alignedSyllables, charXMap, textLayoutResult, formattedMainText)
            }

        val clusters =
            remember(formattedMainText, textLayoutResult, reconstructedWords, alignedSyllables, lyricStyle) {
                val metaList = buildInitialClusterMetas(formattedMainText, textLayoutResult, lineIsRtl)
                for ((wordIdx, word) in reconstructedWords.withIndex()) {
                    if (word.wordLen <= 0) continue
                    val wordText = word.syllables.joinToString("") { it.syllable.text }
                    val wordLevel = isJoiningScript(wordText) || isMixedDirectionWord(wordText)
                    for (m in metasInRange(metaList, word.startIndex, word.endIndex)) {
                        if (formattedMainText[m.start].isWhitespace()) continue
                        m.isHeavy = true
                        m.isJoiningScript = wordLevel
                        m.wordIndex = wordIdx
                        m.wordStartMs = word.wordStartTimeMs
                        m.wordEndMs = word.wordEndTimeMs
                    }
                }
                buildVisualClusters(
                    metaList = metaList,
                    alignedSyllables = alignedSyllables,
                    formattedMainText = formattedMainText,
                    lineBaselines = lineBaselines,
                    lyricStyle = lyricStyle,
                    expressiveAccent = expressiveAccent,
                    textMeasurer = textMeasurer,
                )
            }

        val statics =
            remember(
                clusters,
                romanStartShift,
                lineExtraHeight,
                lineIsRtl,
                lineLefts,
                lineRights,
                lineStarts,
                lineWidths,
                fontSizePx,
            ) {
                buildClusterStatics(
                    clusters = clusters,
                    romanStartShift = romanStartShift,
                    lineExtraHeight = lineExtraHeight,
                    lineIsRtl = lineIsRtl,
                    lineLefts = lineLefts,
                    lineRights = lineRights,
                    lineStarts = lineStarts,
                    lineWidths = lineWidths,
                    computePivotY = { it.subLayout.size.height * 0.72f },
                )
            }

        val spicyStatics =
            remember(clusters, alignedSyllables, formattedMainText) {
                buildSpicyStatics(
                    clusters = clusters,
                    alignedSyllables = alignedSyllables,
                    formattedMainText = formattedMainText,
                )
            }

        val romanLines = remember(romanClusters, lineCount) { groupRomanClustersByLine(romanClusters, lineCount) }
        val romanStatics =
            remember(
                romanLines,
                charXMap,
                formattedMainText,
                romanStartShift,
                lineBaselines,
                lineBottoms,
                lineLefts,
                lineRights,
                lineStarts,
                lineIsRtl,
                alignment,
                widthPx,
                lineCount,
                fontSizePx,
                lineExtraHeight,
                totalWidth,
                extraPaddingPx,
            ) {
                buildRomanStatics(
                    romanLines = romanLines,
                    charXMap = charXMap,
                    mainText = formattedMainText,
                    romanStartShift = romanStartShift,
                    lineBaselines = lineBaselines,
                    lineBottoms = lineBottoms,
                    lineLefts = lineLefts,
                    lineRights = lineRights,
                    lineStarts = lineStarts,
                    lineIsRtl = lineIsRtl,
                    alignment = alignment,
                    canvasWidthPx = widthPx.toFloat(),
                    lineCount = lineCount,
                    fontSizePx = fontSizePx,
                    lineExtraHeight = lineExtraHeight,
                    totalWidth = totalWidth,
                    extraPaddingPx = extraPaddingPx,
                )
            }

        val litColorCache = remember { ColorAlphaCache() }
        val unlitColorCache = remember { ColorAlphaCache() }
        val glowColorCache = remember { ColorAlphaCache() }
        val shadowCache = remember { SpicyShadowCache() }
        val glowLayerPaint = remember { Paint() }
        val pastBrushCache = remember { SolidColorCache() }
        val romanPastBrushCache = remember { SolidColorCache() }
        val unlitBrushCache = remember { SolidColorCache() }
        val inactiveBrushCache = remember { SolidColorCache() }
        // Reusable 2-slot list avoids allocating a List<Color> per cluster per frame.
        val edgeColors = remember { ArrayList<Color>(2).apply { add(Color.White); add(Color.Transparent) } }

        val n = clusters.size
        val effectiveEndMs = max(spicyStatics.lineStartMs, adjustedEndTimeMs ?: spicyStatics.lineEndMs)
        val yDamping = if (isBloom) BLOOM_Y_DAMPING else SPRING_Y_DAMPING
        val yFreq = if (isBloom) BLOOM_Y_FREQ else SPRING_Y_FREQ
        val scaleDamping = if (isBloom) BLOOM_SCALE_DAMPING else SPRING_SCALE_DAMPING
        val scaleFreq = if (isBloom) BLOOM_SCALE_FREQ else SPRING_SCALE_FREQ
        val liftPeakEm = if (isBloom) BLOOM_LIFT_PEAK_EM else SPRING_LIFT_PEAK_EM
        val idleYEm = if (isBloom) BLOOM_IDLE_Y_EM else SPRING_IDLE_Y_EM
        val swipeEdge = if (isBloom) BLOOM_SWIPE_EDGE else SPRING_SWIPE_EDGE
        val baseGlowAlpha = (if (isBloom) BLOOM_GLOW_ALPHA else SPRING_GLOW_ALPHA) * glowIntensity
        val standardPeakScale = if (isBloom) BLOOM_PEAK_SCALE else SPRING_PEAK_SCALE
        val emphasisPeakScale = if (isBloom) BLOOM_EMPHASIS_SCALE else SPRING_EMPHASIS_SCALE
        val maxTiltDeg = if (isBloom) BLOOM_TILT_DEG else SPRING_TILT_DEG
        val glowMaxBlurPx = fontSizePx * if (isBloom) 0.58f else 0.68f
        val lineSpanMs = (effectiveEndMs - spicyStatics.lineStartMs).coerceAtLeast(1L).toFloat()

        Canvas(
            modifier =
                Modifier
                    .lyricsWordCanvasLayout(
                        mainText = mainText,
                        textLayoutResult = textLayoutResult,
                        lineCount = lineCount,
                        lineExtraHeight = lineExtraHeight,
                        hasSyllableRomanization = hasSyllableRomanization,
                        fontSizePx = fontSizePx,
                        extraPaddingPx = extraPaddingPx,
                    ).graphicsLayer { clip = false },
        ) {
            val wallMs = frameWallTimeMs
            val litColor = litColorCache.get(expressiveAccent, 1f)
            val litTransparent = litColor.copy(alpha = 0f)
            edgeColors[0] = litColor
            edgeColors[1] = litTransparent
            val unlitColor = unlitColorCache.get(expressiveAccent, focusedAlpha())
            val pastBrush = pastBrushCache.get(litColor)
            val unlitBrush = unlitBrushCache.get(unlitColor)

            var mode = 0
            var pos = 0L
            var fxPos = 0L
            var fadeOpacity = 1f
            if (isActiveLine) {
                runtime.hadActive = true
                runtime.exitPos = -1L
                runtime.exitWall = -1L
                pos = latestPosition()
                runtime.lastPos = pos
                fxPos = pos
                mode = 1
            } else if (runtime.hadActive) {
                if (runtime.exitPos < 0L) {
                    runtime.exitPos = runtime.lastPos
                    runtime.exitWall = wallMs
                }
                val speed = Settings.shared.playbackSpeed.coerceAtLeast(0.1f)
                val elapsed = (wallMs - runtime.exitWall).toFloat().coerceAtLeast(0f)
                val curPos = latestPosition()
                val maxExpectedPos = runtime.exitPos + (if (isPlaying) (elapsed * speed).toLong() else 0L) + 400L
                if (abs(curPos - runtime.lastPos) > 400L && curPos < runtime.lastPos || curPos > maxExpectedPos) {
                    runtime.hadActive = false
                } else {
                    val exitPos = runtime.exitPos
                    val started = exitPos > spicyStatics.lineStartMs
                    val needsFinish = started && exitPos < effectiveEndMs
                    val finishMs = if (needsFinish) FINISH_MS else 0f
                    val fxRemainingMs = if (started) max(0f, (spicyStatics.fxEndMs - exitPos) / speed) else 0f
                    val holdMs = max(finishMs, fxRemainingMs)
                    fadeOpacity =
                        if (elapsed <= finishMs) {
                            1f
                        } else {
                            (1f - (elapsed - finishMs) / FADE_OUT_MS).coerceIn(0f, 1f)
                        }
                    if (elapsed >= max(holdMs, finishMs + FADE_OUT_MS)) {
                        runtime.hadActive = false
                    } else if (elapsed < holdMs) {
                        mode = 1
                        fxPos = exitPos + (elapsed * speed).toLong()
                        pos =
                            if (elapsed < finishMs) {
                                val t = LinearOutSlowInEasing.transform(elapsed / finishMs)
                                exitPos + ((effectiveEndMs - exitPos) * t).toLong()
                            } else {
                                max(exitPos, effectiveEndMs)
                            }
                    } else {
                        mode = 2
                        pos = if (needsFinish) effectiveEndMs else exitPos
                    }
                }
            }

            val baseColor =
                if (mode == 0) {
                    lineColor().let { it.copy(alpha = min(it.alpha, focusedAlpha())) }
                } else {
                    unlitColor
                }
            val baseBrush = if (mode == 0) inactiveBrushCache.get(baseColor) else unlitBrush
            val drawGlowPass = mode == 1 && spicyStatics.hasAnyGlow && baseGlowAlpha > 0.01f
            // In Bloom mode, track a continuous line-wide sweep fraction for silky feathered fills across syllables.
            val bloomGlobalProgress =
                if (isBloom && mode >= 1) {
                    ((pos - spicyStatics.lineStartMs).toFloat() / lineSpanMs).coerceIn(0f, 1f)
                } else {
                    0f
                }

            for (pass in 0..2) {
                if (pass > 0 && mode == 0) continue
                if (pass == 1 && !drawGlowPass) continue

                var glowLayerOpen = false
                if (pass == 1) {
                    glowLayerPaint.alpha = baseGlowAlpha.coerceIn(0f, 1f)
                    drawContext.canvas.saveLayer(
                        Rect(
                            -glowMaxBlurPx * 2f,
                            -glowMaxBlurPx * 2f,
                            size.width + glowMaxBlurPx * 2f,
                            size.height + glowMaxBlurPx * 2f,
                        ),
                        glowLayerPaint,
                    )
                    glowLayerOpen = true
                }

                for (i in 0 until n) {
                    if (spicyStatics.kind[i] == KIND_NONE) continue
                    val vc = clusters[i]
                    val w = spicyStatics.widths[i]
                    val pivotY = spicyStatics.pivotYs[i]
                    val rtl = statics.isRtlLine[i]

                    val elapsed = pos - spicyStatics.startMs[i]
                    val rawProgress = (elapsed / spicyStatics.durMs[i]).coerceIn(0f, 1f)
                    val isLineTimed = spicyStatics.lineSynced[i]

                    val litOpacity =
                        when {
                            mode == 0 -> 0f
                            elapsed < 0f -> 0f
                            isLineTimed && isActiveLine -> (elapsed / LINE_SYNC_FADE_MS).coerceIn(0f, 1f) * fadeOpacity
                            else -> fadeOpacity
                        }

                    var ty = idleYEm * fontSizePx
                    var clusterScale = if (mode == 0) 1f else inactiveScale
                    var tiltDeg = 0f
                    var glowStrength = 0f
                    var glowBlur = 0f

                    if (mode == 1) {
                        val fxElapsed = (fxPos - spicyStatics.startMs[i]) - spicyStatics.letterDelayMs[i]
                        if (fxElapsed > 0f) {
                            val sec = fxElapsed / 1000f
                            val ySpring = dampedSpring(sec, yDamping, yFreq)
                            val liftTarget = liftPeakEm * fontSizePx
                            val holdFrac = if (isBloom) 0.68f else 0.46f
                            val settleY = liftTarget * holdFrac
                            val postEase = ((fxElapsed - 240f) / 620f).coerceIn(0f, 1f)
                            val blendedLift = liftTarget + (settleY - liftTarget) * postEase
                            // Keep a gentle float during sustained notes and relax back to baseline on exit fade.
                            val rawTy = (idleYEm * fontSizePx) + (blendedLift - idleYEm * fontSizePx) * ySpring
                            ty = rawTy * fadeOpacity + (idleYEm * fontSizePx) * (1f - fadeOpacity)

                            val peakScale = if (spicyStatics.emphasise[i]) emphasisPeakScale else standardPeakScale
                            val sSpring = dampedSpring(sec, scaleDamping, scaleFreq)
                            val decay = exp(-sec * 1.95f)
                            val pulseScale = inactiveScale + (1f - inactiveScale) * sSpring.coerceIn(0f, 1.38f)
                            val swellBonus = (peakScale - 1f) * sin((sec * 4.6f).coerceIn(0f, PI.toFloat())) * decay
                            val breatheBonus =
                                if (spicyStatics.breathe[i] && fxElapsed < spicyStatics.durMs[i]) {
                                    0.032f * sin(sec * 5.0f) * (1f - (fxElapsed / spicyStatics.durMs[i]).coerceIn(0f, 1f))
                                } else {
                                    0f
                                }
                            val rawScale = (pulseScale + swellBonus + breatheBonus).coerceIn(inactiveScale * 0.96f, 1.24f)
                            clusterScale = rawScale * fadeOpacity + inactiveScale * (1f - fadeOpacity)

                            val tiltWeight = if (spicyStatics.emphasise[i]) 1f else 0.48f
                            tiltDeg =
                                spicyStatics.tiltSign[i] *
                                    maxTiltDeg *
                                    tiltWeight *
                                    sin((sec * 4.9f).coerceIn(0f, PI.toFloat())) *
                                    decay *
                                    fadeOpacity
                        }

                        if (pass == 1 && spicyStatics.hasGlow[i] && fxElapsed > 0f) {
                            val gDur = spicyStatics.glowDurMs[i]
                            if (fxElapsed < gDur) {
                                val gProg = fxElapsed / gDur
                                val gEnv = spicyGlowEnvelope(gProg)
                                val gSpring = dampedSpring(fxElapsed / 1000f, SPRING_GLOW_DAMPING, SPRING_GLOW_FREQ)
                                val emphasisBoost = if (spicyStatics.emphasise[i]) 1f else 0.68f
                                glowStrength = (gEnv * gSpring.coerceIn(0f, 1.22f) * emphasisBoost).coerceIn(0f, 1f) * fadeOpacity
                                glowBlur = fontSizePx * (if (isBloom) 0.24f + 0.38f * gEnv else 0.30f + 0.46f * gEnv)
                            }
                        }
                    }

                    if (pass == 1 && glowStrength <= 0.01f) continue
                    if (pass == 2 && litOpacity <= 0.001f) continue

                    val effectiveProgress =
                        if (isBloom && !isLineTimed) {
                            val localStartFrac = ((spicyStatics.startMs[i] - spicyStatics.lineStartMs) / lineSpanMs).coerceIn(0f, 0.99f)
                            val localEndFrac = ((spicyStatics.endMs[i] - spicyStatics.lineStartMs) / lineSpanMs).coerceIn(localStartFrac + 0.01f, 1f)
                            val spanProgress = ((bloomGlobalProgress - localStartFrac) / (localEndFrac - localStartFrac)).coerceIn(0f, 1f)
                            max(rawProgress * 0.72f + spanProgress * 0.28f, rawProgress * 0.85f)
                        } else {
                            rawProgress
                        }
                    val edgeStartFrac =
                        if (isLineTimed) {
                            if (elapsed >= 0f) 1f + swipeEdge else -swipeEdge
                        } else {
                            effectiveProgress * (1f + swipeEdge) - swipeEdge
                        }
                    val fullyLit = edgeStartFrac >= 1f
                    if (pass == 2 && edgeStartFrac + swipeEdge <= 0f) continue

                    val posX = statics.baseX[i] + extraPaddingPx
                    val posY = statics.baseY[i] + extraPaddingPx + ty

                    val needsTransform = abs(clusterScale - 1f) > 0.001f || abs(tiltDeg) > 0.05f
                    if (!needsTransform) {
                        val offset = Offset(posX, posY)
                        drawSpicyClusterPass(
                            pass = pass,
                            layout = vc.subLayout,
                            offset = offset,
                            w = w,
                            rtl = rtl,
                            edgeStartFrac = edgeStartFrac,
                            swipeEdge = swipeEdge,
                            fullyLit = fullyLit,
                            baseBrush = baseBrush,
                            pastBrush = pastBrush,
                            edgeColors = edgeColors,
                            litOpacity = litOpacity,
                            expressiveAccent = expressiveAccent,
                            glowStrength = glowStrength,
                            glowBlur = glowBlur,
                            emphasise = spicyStatics.emphasise[i],
                            glowColorCache = glowColorCache,
                            shadowCache = shadowCache,
                        )
                    } else {
                        withTransform({
                            translate(left = posX, top = posY)
                            val pivot = Offset(w * 0.5f, pivotY)
                            if (abs(tiltDeg) > 0.05f) {
                                rotate(degrees = tiltDeg, pivot = pivot)
                            }
                            if (abs(clusterScale - 1f) > 0.001f) {
                                scale(clusterScale, clusterScale, pivot)
                            }
                        }) {
                            drawSpicyClusterPass(
                                pass = pass,
                                layout = vc.subLayout,
                                offset = Offset.Zero,
                                w = w,
                                rtl = rtl,
                                edgeStartFrac = edgeStartFrac,
                                swipeEdge = swipeEdge,
                                fullyLit = fullyLit,
                                baseBrush = baseBrush,
                                pastBrush = pastBrush,
                                edgeColors = edgeColors,
                                litOpacity = litOpacity,
                                expressiveAccent = expressiveAccent,
                                glowStrength = glowStrength,
                                glowBlur = glowBlur,
                                emphasise = spicyStatics.emphasise[i],
                                glowColorCache = glowColorCache,
                                shadowCache = shadowCache,
                            )
                        }
                    }
                }

                if (glowLayerOpen) {
                    drawContext.canvas.restore()
                }
            }

            if (romanLines.isNotEmpty()) {
                if (mode == 0) {
                    drawRomanizedWordClusters(
                        romanStatics = romanStatics,
                        isActiveLine = false,
                        activeSylIdx = -1,
                        activeLineIdx = -1,
                        curGX = 0f,
                        isActiveSylLastOfLine = false,
                        activeSylProgress = 0f,
                        gradientWidth = gradientWidth,
                        pastBrush = pastBrush,
                        unlitBrush = unlitBrush,
                        litColor = litColor,
                        unlitColor = unlitColor,
                        lineColor = lineColor(),
                        curSimpleState = 0f,
                        expressiveAccent = expressiveAccent,
                    )
                } else {
                    var activeSylIdx = -1
                    var curGX = 0f
                    var activeSylProgress = 0f
                    for (sIdx in alignedSyllables.indices) {
                        val s = alignedSyllables[sIdx].syllable
                        val ss = (s.startTime * 1000).toLong()
                        val se = (s.endTime * 1000).toLong()
                        if (pos >= ss) {
                            activeSylIdx = sIdx
                            val dur = (se - ss).coerceAtLeast(1L)
                            activeSylProgress = ((pos - ss).coerceIn(0L, dur)).toFloat() / dur.toFloat()
                            val sgStart = sylBounds.startX[sIdx]
                            val sgEnd = sylBounds.endX[sIdx]
                            curGX = sgStart + (sgEnd - sgStart) * activeSylProgress
                        } else {
                            break
                        }
                    }
                    val maxOffset = maxOf(0, formattedMainText.length - 1)
                    val activeLineIdx =
                        if (activeSylIdx != -1) {
                            textLayoutResult.getLineForOffset(alignedSyllables[activeSylIdx].startOffset.coerceIn(0, maxOffset))
                        } else {
                            -1
                        }
                    val isLastOfLine =
                        if (activeSylIdx != -1 && activeLineIdx != -1) {
                            if (activeSylIdx == alignedSyllables.lastIndex) {
                                true
                            } else {
                                textLayoutResult.getLineForOffset(
                                    alignedSyllables[activeSylIdx + 1].startOffset.coerceIn(0, maxOffset),
                                ) > activeLineIdx
                            }
                        } else {
                            false
                        }
                    val romanLitColor = lerp(unlitColor, litColor, fadeOpacity)
                    drawRomanizedWordClusters(
                        romanStatics = romanStatics,
                        isActiveLine = true,
                        activeSylIdx = activeSylIdx,
                        activeLineIdx = activeLineIdx,
                        curGX = curGX,
                        isActiveSylLastOfLine = isLastOfLine,
                        activeSylProgress = activeSylProgress,
                        gradientWidth = gradientWidth,
                        pastBrush = romanPastBrushCache.get(romanLitColor),
                        unlitBrush = unlitBrush,
                        litColor = romanLitColor,
                        unlitColor = unlitColor,
                        lineColor = Color.Unspecified,
                        curSimpleState = 1f,
                        expressiveAccent = expressiveAccent,
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawSpicyClusterPass(
    pass: Int,
    layout: TextLayoutResult,
    offset: Offset,
    w: Float,
    rtl: Boolean,
    edgeStartFrac: Float,
    swipeEdge: Float,
    fullyLit: Boolean,
    baseBrush: Brush,
    pastBrush: Brush,
    edgeColors: List<Color>,
    litOpacity: Float,
    expressiveAccent: Color,
    glowStrength: Float,
    glowBlur: Float,
    emphasise: Boolean,
    glowColorCache: ColorAlphaCache,
    shadowCache: SpicyShadowCache,
) {
    when (pass) {
        0 -> {
            drawText(
                textLayoutResult = layout,
                topLeft = offset,
                brush = baseBrush,
                shadow = LyricsClearShadow,
            )
        }

        1 -> {
            val glowColor = glowColorCache.get(expressiveAccent, glowStrength)
            drawText(
                textLayoutResult = layout,
                topLeft = offset,
                brush = SpicyGlowFillBrush,
                shadow = shadowCache.get(glowColor, glowBlur),
            )
            if (emphasise && glowStrength > 0.35f) {
                // Crisp inner halo adds depth on sustained emphasis syllables.
                val coreColor = glowColorCache.get(expressiveAccent, glowStrength * 0.65f)
                drawText(
                    textLayoutResult = layout,
                    topLeft = offset,
                    brush = SpicyGlowFillBrush,
                    shadow = shadowCache.get(coreColor, glowBlur * 0.42f),
                )
            }
        }

        else -> {
            val x0 = edgeStartFrac * w
            val x1 = (edgeStartFrac + swipeEdge) * w
            val gradStart = (if (rtl) w - x0 else x0) + offset.x
            val gradEnd = (if (rtl) w - x1 else max(x1, x0 + 0.01f)) + offset.x
            drawText(
                textLayoutResult = layout,
                topLeft = offset,
                brush =
                    if (fullyLit) {
                        pastBrush
                    } else {
                        Brush.horizontalGradient(
                            colors = edgeColors,
                            startX = gradStart,
                            endX = gradEnd,
                        )
                    },
                alpha = litOpacity,
                shadow = LyricsClearShadow,
            )
        }
    }
}
