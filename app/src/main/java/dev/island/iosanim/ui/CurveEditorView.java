package dev.island.iosanim.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.LinearInterpolator;

import java.util.Locale;

import dev.island.iosanim.anim.RateCurve;

/**
 * Interactive touch curve editor displaying real elapsed time (seconds) on X and normalized
 * animation progress on Y, plus an animated live speed-preview bar along the top edge.
 */
public final class CurveEditorView extends View {

    public interface Listener {
        void onSelectionChanged(RateCurve curve, int selectedIndex);

        void onCurveChanging(RateCurve curve, int selectedIndex);

        void onCurveCommitted(RateCurve curve, int selectedIndex);
    }

    private static final int SAMPLE_STEPS = 80;

    private final Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint diagPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint crossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint areaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint curvePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pointStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint previewDotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path curvePath = new Path();
    private final Path areaPath = new Path();
    private final RectF cardRect = new RectF();
    private final RectF graphRect = new RectF();
    private final RectF trackRect = new RectF();
    private final RectF badgeRect = new RectF();

    private RateCurve curve = RateCurve.linear();
    private float durationMs = 333f;
    private int selectedIndex = -1;
    private int dragIndex = -1;
    private float dragStartRawX;
    private float dragStartRawY;
    private boolean modifiedDuringDrag;
    private float previewTime = 0f;
    private ValueAnimator previewAnimator;
    private Listener listener;

    private int accentColor;
    private int mutedTextColor;
    private int cardBgColor;

    public CurveEditorView(Context context) {
        super(context);
        initPaints();
        refreshThemeColors();
    }

    private void initPaints() {
        cardPaint.setStyle(Paint.Style.FILL);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(dp(1f));

        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(dp(0.8f));

        diagPaint.setStyle(Paint.Style.STROKE);
        diagPaint.setStrokeWidth(dp(1.2f));
        diagPaint.setPathEffect(new DashPathEffect(new float[]{dp(5f), dp(4f)}, 0f));

        crossPaint.setStyle(Paint.Style.STROKE);
        crossPaint.setStrokeWidth(dp(1f));
        crossPaint.setPathEffect(new DashPathEffect(new float[]{dp(4f), dp(3f)}, 0f));

        areaPaint.setStyle(Paint.Style.FILL);
        curvePaint.setStyle(Paint.Style.STROKE);
        curvePaint.setStrokeWidth(dp(2.6f));
        curvePaint.setStrokeCap(Paint.Cap.ROUND);
        curvePaint.setStrokeJoin(Paint.Join.ROUND);

        axisTextPaint.setTextSize(sp(10.5f));
        badgePaint.setStyle(Paint.Style.FILL);
        badgeTextPaint.setTextSize(sp(11f));

        pointFillPaint.setStyle(Paint.Style.FILL);
        pointStrokePaint.setStyle(Paint.Style.STROKE);
        pointStrokePaint.setStrokeWidth(dp(2.2f));
        haloPaint.setStyle(Paint.Style.FILL);

        trackBgPaint.setStyle(Paint.Style.FILL);
        trackPillPaint.setStyle(Paint.Style.FILL);
        previewDotPaint.setStyle(Paint.Style.FILL);
    }

    private void refreshThemeColors() {
        boolean dark = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        accentColor = dark ? Color.rgb(100, 181, 246) : Color.rgb(25, 118, 210);
        mutedTextColor = dark ? Color.rgb(176, 184, 196) : Color.rgb(95, 105, 118);
        cardBgColor = dark ? Color.rgb(30, 34, 41) : Color.rgb(246, 248, 252);

        cardPaint.setColor(cardBgColor);
        borderPaint.setColor(dark ? Color.rgb(58, 65, 76) : Color.rgb(214, 222, 234));
        gridPaint.setColor(dark ? Color.argb(46, 255, 255, 255) : Color.argb(30, 0, 0, 0));
        diagPaint.setColor(dark ? Color.argb(72, 255, 255, 255) : Color.argb(56, 0, 0, 0));
        crossPaint.setColor(Color.argb(140, Color.red(accentColor), Color.green(accentColor),
                Color.blue(accentColor)));
        curvePaint.setColor(accentColor);
        axisTextPaint.setColor(mutedTextColor);
        badgePaint.setColor(dark ? Color.argb(210, 44, 52, 66) : Color.argb(230, 232, 241, 253));
        badgeTextPaint.setColor(dark ? Color.rgb(225, 236, 250) : Color.rgb(19, 77, 148));
        haloPaint.setColor(Color.argb(56, Color.red(accentColor), Color.green(accentColor),
                Color.blue(accentColor)));
        trackBgPaint.setColor(dark ? Color.rgb(44, 50, 60) : Color.rgb(225, 231, 240));
        trackPillPaint.setColor(accentColor);
        previewDotPaint.setColor(dark ? Color.rgb(255, 213, 79) : Color.rgb(245, 124, 0));
        rebuildAreaShader();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setDurationMs(float durationMs) {
        float clamped = Float.isFinite(durationMs) ? Math.max(80f, Math.min(2000f, durationMs)) : 333f;
        if (Math.abs(clamped - this.durationMs) < 0.5f) return;
        this.durationMs = clamped;
        restartPreviewAnimator();
        invalidate();
    }

    public float getDurationMs() {
        return durationMs;
    }

    public void setCurve(RateCurve newCurve) {
        RateCurve next = newCurve != null ? newCurve : RateCurve.linear();
        this.curve = next;
        if (next.pointCount() <= 2) {
            selectedIndex = -1;
        } else if (selectedIndex <= 0 || selectedIndex >= next.pointCount() - 1) {
            selectedIndex = 1;
        }
        dragIndex = -1;
        invalidate();
        if (listener != null) listener.onSelectionChanged(this.curve, selectedIndex);
    }

    public RateCurve getCurve() {
        return curve;
    }

    public int getSelectedIndex() {
        return selectedIndex;
    }

    public void selectPoint(int index) {
        if (index > 0 && index < curve.pointCount() - 1) {
            selectedIndex = index;
        } else {
            selectedIndex = -1;
        }
        invalidate();
        if (listener != null) listener.onSelectionChanged(curve, selectedIndex);
    }

    public boolean addMidpoint() {
        if (curve.pointCount() >= RateCurve.MAX_POINTS) return false;
        int seg = curve.findWidestSegmentIndex();
        float midX = 0.5f * (curve.pointX(seg) + curve.pointX(seg + 1));
        float midY = curve.at(midX);
        return insertAndCommit(midX, midY);
    }

    public boolean removeSelectedPoint() {
        if (selectedIndex <= 0 || selectedIndex >= curve.pointCount() - 1 || curve.pointCount() <= 2) {
            return false;
        }
        RateCurve next = curve.withPointRemoved(selectedIndex);
        if (next == curve) return false;
        curve = next;
        if (curve.pointCount() <= 2) {
            selectedIndex = -1;
        } else {
            selectedIndex = Math.min(selectedIndex, curve.pointCount() - 2);
        }
        invalidate();
        if (listener != null) listener.onCurveCommitted(curve, selectedIndex);
        return true;
    }

    public boolean updateSelectedPoint(float xNorm, float yNorm) {
        if (selectedIndex <= 0 || selectedIndex >= curve.pointCount() - 1) return false;
        RateCurve next = curve.withPointMoved(selectedIndex, xNorm, yNorm);
        if (next == curve) return false;
        curve = next;
        invalidate();
        if (listener != null) listener.onCurveCommitted(curve, selectedIndex);
        return true;
    }

    private boolean insertAndCommit(float xNorm, float yNorm) {
        RateCurve next = curve.withPointAdded(xNorm, yNorm);
        if (next == curve) return false;
        curve = next;
        selectedIndex = findNearestInterior(xNorm, yNorm);
        invalidate();
        if (listener != null) listener.onCurveCommitted(curve, selectedIndex);
        return true;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        refreshThemeColors();
        restartPreviewAnimator();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopPreviewAnimator();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE) {
            restartPreviewAnimator();
        } else {
            stopPreviewAnimator();
        }
    }

    private void restartPreviewAnimator() {
        stopPreviewAnimator();
        if (!isAttachedToWindow() || getWindowVisibility() != VISIBLE) return;
        final float activeMs = Math.max(80f, durationMs);
        final float cycleMs = activeMs + 650f;
        final float activeFraction = activeMs / cycleMs;
        previewAnimator = ValueAnimator.ofFloat(0f, 1f);
        previewAnimator.setDuration(Math.round(cycleMs));
        previewAnimator.setRepeatCount(ValueAnimator.INFINITE);
        previewAnimator.setInterpolator(new LinearInterpolator());
        previewAnimator.addUpdateListener(anim -> {
            float raw = (float) anim.getAnimatedValue();
            previewTime = Math.min(1f, raw / activeFraction);
            invalidate();
        });
        previewAnimator.start();
    }

    private void stopPreviewAnimator() {
        if (previewAnimator != null) {
            previewAnimator.cancel();
            previewAnimator = null;
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        cardRect.set(dp(1f), dp(1f), Math.max(dp(2f), w - dp(1f)), Math.max(dp(2f), h - dp(1f)));
        float padLeft = dp(38f);
        float padRight = dp(16f);
        float padTop = dp(36f);
        float padBottom = dp(28f);
        graphRect.set(padLeft, padTop, Math.max(padLeft + 10f, w - padRight),
                Math.max(padTop + 10f, h - padBottom));
        trackRect.set(padLeft, dp(12f), graphRect.right, dp(20f));
        rebuildAreaShader();
    }

    private void rebuildAreaShader() {
        if (graphRect.height() <= 0f) return;
        areaPaint.setShader(new LinearGradient(
                0f, graphRect.top, 0f, graphRect.bottom,
                Color.argb(72, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
                Color.argb(6, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)),
                Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float radius = dp(12f);
        canvas.drawRoundRect(cardRect, radius, radius, cardPaint);
        canvas.drawRoundRect(cardRect, radius, radius, borderPaint);

        drawPreviewTrack(canvas);
        drawGridAndAxes(canvas);
        drawCurve(canvas);
        drawControlPoints(canvas);
        drawPreviewDot(canvas);
        drawBadge(canvas);
    }

    private void drawPreviewTrack(Canvas canvas) {
        float r = trackRect.height() * 0.5f;
        canvas.drawRoundRect(trackRect, r, r, trackBgPaint);
        float progress = curve.at(previewTime);
        float maxSlide = Math.max(0f, trackRect.width() - dp(38f));
        float pillW = dp(38f) - dp(12f) * progress;
        float left = trackRect.left + maxSlide * progress;
        float halfPad = (trackRect.height() - dp(6f)) * 0.5f;
        canvas.drawRoundRect(left, trackRect.top + halfPad, left + pillW, trackRect.bottom - halfPad,
                dp(3f), dp(3f), trackPillPaint);
    }

    private void drawGridAndAxes(Canvas canvas) {
        for (int i = 0; i <= 4; i++) {
            float f = i / 4f;
            float x = xToPx(f);
            float y = yToPx(f);
            canvas.drawLine(x, graphRect.top, x, graphRect.bottom, gridPaint);
            canvas.drawLine(graphRect.left, y, graphRect.right, y, gridPaint);

            String yLabel = String.format(Locale.US, "%.2f", f);
            float tw = axisTextPaint.measureText(yLabel);
            Paint.FontMetrics fm = axisTextPaint.getFontMetrics();
            canvas.drawText(yLabel, graphRect.left - dp(6f) - tw,
                    y - (fm.ascent + fm.descent) * 0.5f, axisTextPaint);

            float sec = (durationMs / 1000f) * f;
            String xLabel = i == 0 ? "0s" : String.format(Locale.US, "%.2fs", sec);
            float xTw = axisTextPaint.measureText(xLabel);
            float labelX = x - xTw * 0.5f;
            if (i == 0) labelX = x;
            if (i == 4) labelX = x - xTw;
            canvas.drawText(xLabel, labelX, graphRect.bottom + dp(17f), axisTextPaint);
        }
        canvas.drawLine(xToPx(0f), yToPx(0f), xToPx(1f), yToPx(1f), diagPaint);
    }

    private void drawCurve(Canvas canvas) {
        curvePath.reset();
        areaPath.reset();
        float startX = xToPx(0f);
        float startY = yToPx(0f);
        curvePath.moveTo(startX, startY);
        areaPath.moveTo(startX, graphRect.bottom);
        areaPath.lineTo(startX, startY);

        for (int i = 1; i <= SAMPLE_STEPS; i++) {
            float t = i / (float) SAMPLE_STEPS;
            float px = xToPx(t);
            float py = yToPx(curve.at(t));
            curvePath.lineTo(px, py);
            areaPath.lineTo(px, py);
        }
        areaPath.lineTo(xToPx(1f), graphRect.bottom);
        areaPath.close();

        canvas.drawPath(areaPath, areaPaint);
        canvas.drawPath(curvePath, curvePaint);
    }

    private void drawControlPoints(Canvas canvas) {
        int count = curve.pointCount();
        for (int i = 0; i < count; i++) {
            float px = xToPx(curve.pointX(i));
            float py = yToPx(curve.pointY(i));
            boolean endpoint = i == 0 || i == count - 1;
            boolean selected = i == selectedIndex;
            if (selected) {
                canvas.drawLine(graphRect.left, py, px, py, crossPaint);
                canvas.drawLine(px, py, px, graphRect.bottom, crossPaint);
                canvas.drawCircle(px, py, dp(15f), haloPaint);
            }
            float r = endpoint ? dp(4.5f) : (selected ? dp(7.5f) : dp(6f));
            pointFillPaint.setColor(selected ? accentColor : cardBgColor);
            pointStrokePaint.setColor(endpoint ? mutedTextColor : accentColor);
            canvas.drawCircle(px, py, r, pointFillPaint);
            canvas.drawCircle(px, py, r, pointStrokePaint);
        }
    }

    private void drawPreviewDot(Canvas canvas) {
        float px = xToPx(previewTime);
        float py = yToPx(curve.at(previewTime));
        canvas.drawCircle(px, py, dp(4.2f), previewDotPaint);
    }

    private void drawBadge(Canvas canvas) {
        int active = selectedIndex > 0 && selectedIndex < curve.pointCount() - 1 ? selectedIndex : -1;
        String text;
        if (active >= 0) {
            float x = curve.pointX(active);
            float y = curve.pointY(active);
            float sec = x * durationMs / 1000f;
            text = String.format(Locale.US, "点#%d  %.3fs (%d%%) → 进度 %.2f",
                    active, sec, Math.round(x * 100f), y);
        } else {
            text = String.format(Locale.US, "总时长 %.2fs · 点击曲线区域添加/拖动控制点",
                    durationMs / 1000f);
        }
        float tw = badgeTextPaint.measureText(text);
        float bx = graphRect.left + dp(8f);
        float by = graphRect.top + dp(8f);
        float bw = Math.min(graphRect.width() - dp(16f), tw + dp(14f));
        float bh = dp(22f);
        badgeRect.set(bx, by, bx + bw, by + bh);
        canvas.drawRoundRect(badgeRect, dp(6f), dp(6f), badgePaint);
        Paint.FontMetrics fm = badgeTextPaint.getFontMetrics();
        canvas.drawText(text, bx + dp(7f),
                badgeRect.centerY() - (fm.ascent + fm.descent) * 0.5f, badgeTextPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        float x = event.getX();
        float y = event.getY();
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                if (x < graphRect.left - dp(20f) || x > graphRect.right + dp(20f)
                        || y < graphRect.top - dp(20f) || y > graphRect.bottom + dp(20f)) {
                    return false;
                }
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                dragStartRawX = x;
                dragStartRawY = y;
                modifiedDuringDrag = false;
                dragIndex = hitTestInterior(x, y);
                if (dragIndex > 0) {
                    selectedIndex = dragIndex;
                    invalidate();
                    if (listener != null) listener.onSelectionChanged(curve, selectedIndex);
                    return true;
                }
                if (graphRect.contains(x, y) && curve.pointCount() < RateCurve.MAX_POINTS) {
                    float nx = pxToX(x);
                    float ny = pxToY(y);
                    RateCurve next = curve.withPointAdded(nx, ny);
                    if (next != curve) {
                        curve = next;
                        dragIndex = findNearestInterior(nx, ny);
                        selectedIndex = dragIndex;
                        modifiedDuringDrag = true;
                        invalidate();
                        if (listener != null) listener.onCurveChanging(curve, selectedIndex);
                        return true;
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_MOVE -> {
                if (dragIndex > 0) {
                    if (Math.hypot(x - dragStartRawX, y - dragStartRawY) > dp(2f)) {
                        modifiedDuringDrag = true;
                    }
                    RateCurve next = curve.withPointMoved(dragIndex, pxToX(x), pxToY(y));
                    if (next != curve) {
                        curve = next;
                        modifiedDuringDrag = true;
                        invalidate();
                        if (listener != null) listener.onCurveChanging(curve, selectedIndex);
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                if (dragIndex > 0 && modifiedDuringDrag && listener != null) {
                    listener.onCurveCommitted(curve, selectedIndex);
                }
                dragIndex = -1;
                modifiedDuringDrag = false;
                return true;
            }
            default -> {
                return super.onTouchEvent(event);
            }
        }
    }

    private int hitTestInterior(float px, float py) {
        float maxDist = dp(28f);
        int best = -1;
        float bestDist = maxDist;
        for (int i = 1; i < curve.pointCount() - 1; i++) {
            float d = (float) Math.hypot(px - xToPx(curve.pointX(i)), py - yToPx(curve.pointY(i)));
            if (d <= bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return best;
    }

    private int findNearestInterior(float nx, float ny) {
        int best = -1;
        float bestDist = Float.MAX_VALUE;
        for (int i = 1; i < curve.pointCount() - 1; i++) {
            float dx = curve.pointX(i) - nx;
            float dy = curve.pointY(i) - ny;
            float dist = dx * dx + dy * dy;
            if (dist < bestDist) {
                bestDist = dist;
                best = i;
            }
        }
        return best;
    }

    private float xToPx(float xNorm) {
        return graphRect.left + graphRect.width() * xNorm;
    }

    private float yToPx(float yNorm) {
        return graphRect.bottom - graphRect.height() * yNorm;
    }

    private float pxToX(float px) {
        return Math.max(0f, Math.min(1f, (px - graphRect.left) / Math.max(1f, graphRect.width())));
    }

    private float pxToY(float py) {
        return Math.max(0f, Math.min(1f, (graphRect.bottom - py) / Math.max(1f, graphRect.height())));
    }

    private float dp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                getResources().getDisplayMetrics());
    }
}
