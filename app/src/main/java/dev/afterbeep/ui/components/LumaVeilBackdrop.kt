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

/**
 * Native Android 13+ AGSL RuntimeShader inspired by the Luma Veil shader:
 * flowing multi-wave light veil + luminance-masked honeycomb dot lattice +
 * subtle RGB prismatic dispersion + film grain.
 *
 * Runs directly on Adreno 740 GPU via Compose ShaderBrush (zero WebView overhead).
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

float waveBand(float2 q, float angle, float phase, float speed, float width) {
    float2 dir = float2(cos(angle), sin(angle));
    float2 warp = float2(
        gradNoise(q * 1.45 + float2(uTime * 0.28, -uTime * 0.21)),
        gradNoise(q * 1.45 + float2(-uTime * 0.22 + 5.2, uTime * 0.19 + 1.3))
    );
    float2 qw = q + warp * 0.28;
    float prog = fract(uTime * speed + phase) * 2.6 - 1.3;
    float d = dot(qw, dir) - prog;
    float env = sin(clamp(fract(uTime * speed + phase), 0.0, 1.0) * 3.14159265);
    return exp(-(d * d) / (width * width)) * env;
}

float evalVeil(float2 uv) {
    float2 q = (uv - 0.5) * 2.0;
    float w1 = waveBand(q, 2.51, 0.00, 0.16, 0.52);
    float w2 = waveBand(q, 3.92, 0.33, 0.15, 0.55);
    float w3 = waveBand(q, 0.78, 0.66, 0.17, 0.50);
    return clamp((w1 * 0.92 + w2 * 0.88 + w3 * 0.85) * 0.75, 0.0, 1.0);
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

    // Sample veil with subtle chromatic shift along vertical axis
    float2 rgbShift = float2(0.0, 10.0) / res;
    float vR = evalVeil(clamp(uv - rgbShift, 0.0, 1.0));
    float vG = evalVeil(uv);
    float vB = evalVeil(clamp(uv + rgbShift, 0.0, 1.0));

    // Rotate coordinates 45 deg for crisp honeycomb dot matrix
    float2 centered = fragCoord - res * 0.5;
    float c = 0.70710678;
    float2 rotP = float2(centered.x * c - centered.y * c, centered.x * c + centered.y * c);
    float spacing = max(12.0, min(res.x, res.y) * 0.022);
    float dotR = spacing * 0.24;

    float dR = honeycombDot(rotP - float2(0.0, 2.2), spacing, dotR) * smoothstep(0.10, 0.78, vR);
    float dG = honeycombDot(rotP, spacing, dotR) * smoothstep(0.10, 0.78, vG);
    float dB = honeycombDot(rotP + float2(0.0, 2.2), spacing, dotR) * smoothstep(0.10, 0.78, vB);

    float3 veilCol = mix(uBaseColor, uTintColor, vG * 0.42);
    float3 prismDots = float3(dR, dG, dB) * 0.65;
    float grain = (hash12(fragCoord + floor(uTime * 24.0) * 17.3) - 0.5) * 0.035;

    float3 col = clamp(veilCol + prismDots + grain, 0.0, 1.0);
    return half4(half3(col), half(clamp(uIntensity, 0.0, 1.0)));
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
    var elapsedSec by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        val startNanos = withInfiniteAnimationFrameNanos { it }
        while (true) {
            withInfiniteAnimationFrameNanos { now ->
                elapsedSec = (now - startNanos) / 1_000_000_000f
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
        drawRect(brush = ShaderBrush(shader))
    }
}
