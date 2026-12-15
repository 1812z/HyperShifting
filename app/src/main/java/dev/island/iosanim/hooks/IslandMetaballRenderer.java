package dev.island.iosanim.hooks;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RuntimeShader;
import android.os.Build;
import android.util.Log;

import dev.island.iosanim.anim.IslandMetaballMath;
import dev.island.iosanim.anim.IslandMetaballMath.PillRect;

/** GPU AGSL RuntimeShader renderer for the smooth-min liquid metaball bridge between two islands. */
final class IslandMetaballRenderer {

    private static final String SHADER_SOURCE = """
            uniform float4 uRect1;
            uniform float4 uRect2;
            uniform float4 uParams;
            uniform float uAlpha2;
            float sdRoundedBox(float2 p, float2 b, float r) {
                float2 q = abs(p) - b + float2(r);
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }
            half4 main(float2 fragCoord) {
                float d1 = sdRoundedBox(fragCoord - uRect1.xy, uRect1.zw, uParams.x);
                float d2 = sdRoundedBox(fragCoord - uRect2.xy, uRect2.zw, uParams.y);
                float k = uParams.z;
                float d;
                if (k > 0.5) {
                    float h = max(k - abs(d1 - d2), 0.0) / k;
                    d = min(d1, d2) - h * h * k * 0.25;
                } else {
                    d = min(d1, d2);
                }
                float cov = smoothstep(0.65, -0.65, d);
                float w = clamp(0.5 + (d1 - d2) / max(k, 2.0), 0.0, 1.0);
                float a = mix(uParams.w, uAlpha2, w) * cov;
                return half4(0.0, 0.0, 0.0, half(a));
            }
            """;

    private final SystemUiIslandRuntime.Host host;
    private final Paint pillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private RuntimeShader shader;
    private Paint paint;
    private boolean failed;

    IslandMetaballRenderer(SystemUiIslandRuntime.Host host) {
        this.host = host;
    }

    boolean isAvailable() {
        return !failed && Build.VERSION.SDK_INT >= 33;
    }

    boolean drawSplit(Canvas canvas, IslandMetaballMath.FusionState fusion, PillRect main,
            PillRect small) {
        if (draw(canvas, fusion)) return true;
        drawPill(canvas, main);
        drawPill(canvas, small);
        return false;
    }

    private void drawPill(Canvas canvas, PillRect pill) {
        if (pill.alpha <= 0f) return;
        pillPaint.setAlpha(Math.round(255f * pill.alpha));
        canvas.drawRoundRect(pill.left, pill.top, pill.right, pill.bottom,
                pill.cornerRadius, pill.cornerRadius, pillPaint);
    }

    boolean draw(Canvas canvas, IslandMetaballMath.FusionState state) {
        if (state == null || !state.active || !isAvailable()
                || canvas == null || !canvas.isHardwareAccelerated()) {
            return false;
        }
        try {
            if (shader == null) {
                shader = new RuntimeShader(SHADER_SOURCE);
                paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                paint.setShader(shader);
            }
            shader.setFloatUniform("uRect1", state.cx1, state.cy1, state.halfW1, state.halfH1);
            shader.setFloatUniform("uRect2", state.cx2, state.cy2, state.halfW2, state.halfH2);
            shader.setFloatUniform("uParams", state.r1, state.r2, state.k, state.alpha1);
            shader.setFloatUniform("uAlpha2", state.alpha2);
            canvas.drawRect(state.drawLeft, state.drawTop, state.drawRight, state.drawBottom, paint);
            return true;
        } catch (Throwable error) {
            failed = true;
            shader = null;
            paint = null;
            host.log(Log.WARN, "Metaball RuntimeShader disabled", error);
            return false;
        }
    }
}
