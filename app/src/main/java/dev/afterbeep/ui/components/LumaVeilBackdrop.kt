package dev.afterbeep.ui.components

import android.graphics.RuntimeShader
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ShaderBrush
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/**
 * Native Android 13+ AGSL RuntimeShader inspired by the Luma Veil shader:
 * - Multi-wave flowing veil with rounded-box edge bend & corner hug
 * - Turbulence + luma-warped honeycomb dot lattice (silky bent-cloth / moire motion)
 * - Screen-vertical RGB chromatic dispersion + dim-area noise suppression
 * - Subtle film grain dithering
 */
private const val LUMA_VEIL_AGSL = """
uniform float2 uRes;
uniform float uTime;
uniform float uIntensity;
uniform float3 uBaseColor;
uniform float3 uTintColor;

float hash12(float2 p) {
    float3 p3 = fract(float3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float2 hash22(float2 p) {
    float3 p3 = fract(float3(p.xyx) * float3(0.1031, 0.1030, 0.0973));
    p3 += dot(p3, p3.yzx + 33.33);
    float2 h = fract((p3.xx + p3.yz) * p3.zy);
    float a = h.x * 6.2831853;
    return float2(cos(a), sin(a));
}

float gradNoise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float2 u = f * f * f * (f * (f * 6.0 - 15.0) + 10.0);
    float a = dot(hash22(i + float2(0.0, 0.0)), f - float2(0.0, 0.0));
    float b = dot(hash22(i + float2(1.0, 0.0)), f - float2(1.0, 0.0));
    float c = dot(hash22(i + float2(0.0, 1.0)), f - float2(0.0, 1.0));
    float d = dot(hash22(i + float2(1.0, 1.0)), f - float2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

float sdRoundedBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

float waveBand(float2 q, float dNorm, float angle, float phase, float speed, float width) {
    float2 dir = float2(cos(angle), sin(angle));
    float2 warp = float2(
        gradNoise(q * 1.45 + float2(uTime * 0.28, -uTime * 0.21)),
        gradNoise(q * 1.45 + float2(-uTime * 0.22 + 5.2, uTime * 0.19 + 1.3))
    );
    float2 qw = q + warp * 0.30;
    // Edge field bends waves along perimeter and hugs rounded corners
    float dIn = max(0.0, -dNorm);
    float edgeField = exp(-pow(dIn * 5.8, 1.65));
    float prog = fract(uTime * speed + phase) * 2.6 - 1.3;
    float d = (dot(qw, dir) - edgeField * 0.38) - prog;
    float env = sin(clamp(fract(uTime * speed + phase), 0.0, 1.0) * 3.14159265);
    float band = exp(-(d * d) / (width * width)) * env;
    float cornerHug = smoothstep(-0.34, 0.02, dNorm) * 0.34 * smoothstep(0.10, 0.70, band);
    return clamp(band * 0.90 + cornerHug, 0.0, 1.0);
}

float evalVeil(float2 uv) {
    float2 q = (uv - 0.5) * 2.0;
    float dNorm = sdRoundedBox(q, float2(0.96, 0.96), 0.22);
    float w1 = waveBand(q, dNorm, 2.51, 0.00, 0.16, 0.50);
    float w2 = waveBand(q, dNorm, 3.92, 0.33, 0.15, 0.52);
    float w3 = waveBand(q, dNorm, 0.78, 0.66, 0.17, 0.48);
    // Soft perimeter vignette into dark background
    float vig = 1.0 - smoothstep(-0.08, 0.08, dNorm);
    return clamp((w1 * 0.92 + w2 * 0.88 + w3 * 0.85) * 0.76 * vig, 0.0, 1.0);
}

float2 rot45(float2 p) {
    const float c = 0.70710678;
    return float2(p.x * c - p.y * c, p.x * c + p.y * c);
}

float honeycombDot(float2 p, float spacing, float radius) {
    float row = floor(p.y / spacing);
    float offset = mod(row, 2.0) * (spacing * 0.5);
    float2 cell = float2(
        mod(p.x + offset, spacing) - spacing * 0.5,
        mod(p.y, spacing) - spacing * 0.5
    );
    float d = length(cell);
    return smoothstep(radius * 1.35, radius * 0.45, d);
}

half4 main(float2 fragCoord) {
    float2 res = max(uRes, float2(1.0));
    float2 uv = fragCoord / res;

    // Screen-vertical RGB shift vector (in UV and pixel space)
    float2 screenShiftPx = float2(0.0, 3.2);
    float2 rgbShiftUv = screenShiftPx / res;

    float vR = evalVeil(clamp(uv - rgbShiftUv, 0.0, 1.0));
    float vG = evalVeil(uv);
    float vB = evalVeil(clamp(uv + rgbShiftUv, 0.0, 1.0));

    // Smooth turbulence + wave-luminance warp for silky bent-cloth / moire fold motion
    float2 q = (uv - 0.5) * 2.0;
    float2 turbDisp = float2(
        gradNoise(q * 2.1 + float2(uTime * 0.18, -uTime * 0.14)),
        gradNoise(q * 2.1 + float2(-uTime * 0.15 + 9.1, uTime * 0.16 + 4.3))
    ) * 10.5;
    float2 lumaWarpPx = (turbDisp + float2(8.5, 8.5) * vG);

    // Apply screen-vertical RGB shift BEFORE rotating into 45-deg honeycomb lattice
    float2 centered = fragCoord - res * 0.5 + lumaWarpPx;
    float spacing = max(12.0, min(res.x, res.y) * 0.022);
    float dotR = spacing * 0.24;

    float mR = smoothstep(0.18, 0.85, vR);
    float mG = smoothstep(0.18, 0.85, vG);
    float mB = smoothstep(0.18, 0.85, vB);

    float dR = honeycombDot(rot45(centered - screenShiftPx), spacing, dotR) * mR;
    float dG = honeycombDot(rot45(centered), spacing, dotR) * mG;
    float dB = honeycombDot(rot45(centered + screenShiftPx), spacing, dotR) * mB;

    float pAvg = (dR + dG + dB) * 0.3333333;
    float3 pChroma = float3(dR - pAvg, dG - pAvg, dB - pAvg);

    float3 veilCol = mix(uBaseColor, uTintColor, vG * 0.44);
    float3 dotCol = (uTintColor * pAvg * 0.52) + (pChroma * 0.65);
    float grain = (hash12(fragCoord + floor(uTime * 24.0) * 17.3) - 0.5) * 0.028;

    float3 col = clamp(veilCol + dotCol + grain, 0.0, 1.0);
    half a = half(clamp(uIntensity, 0.0, 1.0));
    return half4(half3(col) * a, a);
}
"""

@Composable
fun LumaVeilBackdrop(
    modifier: Modifier = Modifier,
    intensity: Float = 1f,
    warmTint: Boolean = false,
) {
    if (intensity <= 0.005f) return

    val shader = remember { RuntimeShader(LUMA_VEIL_AGSL) }
    val brush = remember(shader) { ShaderBrush(shader) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val baseElapsedNs = (elapsedSec * 1_000_000_000f).toLong()
            val startNanos = withInfiniteAnimationFrameNanos { it }
            while (true) {
                withInfiniteAnimationFrameNanos { now ->
                    elapsedSec = (baseElapsedNs + (now - startNanos)) / 1_000_000_000f
                }
            }
        }
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        shader.setFloatUniform("uRes", size.width, size.height)
        shader.setFloatUniform("uTime", elapsedSec)
        shader.setFloatUniform("uIntensity", intensity)
        shader.setFloatUniform("uBaseColor", 0.055f, 0.060f, 0.075f)
        if (warmTint) {
            shader.setFloatUniform("uTintColor", 1.0f, 0.72f, 0.48f)
        } else {
            shader.setFloatUniform("uTintColor", 0.92f, 0.94f, 0.98f)
        }
        drawRect(brush = brush)
    }
}
