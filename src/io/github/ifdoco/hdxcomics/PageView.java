package io.github.ifdoco.hdxcomics;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.animation.DecelerateInterpolator;

/** A settled sheet, its neighbor and the whole turn live on the UI thread. */
final class PageView extends View {
    interface Listener {
        Bitmap bitmap(int index);
        void selected(int index);
        void drawn(int index);
        void sizeChanged(int width, int height);
        void toggleControls();
    }

    private static final float MAX_ZOOM = 4f;
    private static final class Sheet {
        final Bitmap first, second;

        Sheet(Bitmap first, Bitmap second) {
            this.first = first;
            this.second = second;
        }
    }

    private final int count;
    private final boolean rtl;
    private final Listener listener;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final RectF destination = new RectF();
    private final Paint progressPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float contentBottom;
    private final Paint.FontMetrics progressMetrics;
    private final float minMargin;
    private String progressText;
    private final Runnable hideProgress = this::clearProgress;
    private final ScaleGestureDetector scaleDetector;
    private final int touchSlop, flingSpeed;

    // Focus is the actual page requested, not necessarily the first page of a pair.
    // Retain it through regrouping; selected/displayed are always sheet anchors.
    private SpreadPlan plan;
    private int focus, selected, displayed;
    private Sheet shown;
    private ValueAnimator animator;
    private Sheet slideSheet;
    private int slidePage;
    private boolean slideCommits;
    private float slideOffset;

    private VelocityTracker velocity;
    private int pointer = -1;
    private float downX, downY, lastX, lastY, dragDistance;
    private boolean moved, dragging, multitouch;
    private float zoom = 1f, panX, panY;
    private float focusX, focusY;

    PageView(Context context, int count, boolean rtl, int initial, Listener listener) {
        super(context);
        this.count = count;
        this.rtl = rtl;
        this.listener = listener;
        focus = clampPage(initial);
        ViewConfiguration configuration = ViewConfiguration.get(context);
        progressPaint.setColor(0xff9bdec8);
        badge.setColor(0xd910161b);
        progressPaint.setTextAlign(Paint.Align.CENTER);
        progressPaint.setTextSize(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 13f, getResources().getDisplayMetrics()));
        progressMetrics = progressPaint.getFontMetrics();
        minMargin = 28f * getResources().getDisplayMetrics().density;
        touchSlop = configuration.getScaledTouchSlop();
        flingSpeed = configuration.getScaledMinimumFlingVelocity() * 4;
        setBackgroundColor(Color.BLACK);
        setClickable(true);
        setSoundEffectsEnabled(false);

        scaleDetector = new ScaleGestureDetector(context,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector detector) {
                if (shown == null) return false;
                finishSlide();
                focusX = detector.getFocusX();
                focusY = detector.getFocusY();
                return true;
            }

            @Override public boolean onScale(ScaleGestureDetector detector) {
                float newZoom = clamp(zoom * detector.getScaleFactor(), 1f, MAX_ZOOM);
                float newX = detector.getFocusX(), newY = detector.getFocusY();
                panX = newX - getWidth() / 2f - (focusX - getWidth() / 2f - panX) * newZoom / zoom;
                panY = newY - getHeight() / 2f - (focusY - getHeight() / 2f - panY) * newZoom / zoom;
                focusX = newX;
                focusY = newY;
                zoom = newZoom;
                limitPan();
                invalidate();
                return true;
            }
        });
        scaleDetector.setQuickScaleEnabled(false);
    }

    void reflow(SpreadPlan layout) {
        clearProgress();
        finishSlide();
        endTouch();
        shown = slideSheet = null;
        zoom = 1f;
        panX = panY = 0f;
        plan = layout;
        displayed = selected = plan.anchor(focus);
        listener.selected(selected);
        invalidate();
    }

    void jump(int index) {
        if (plan == null) return;
        focus = clampPage(index);
        clearProgress();
        selected = plan.anchor(focus);
        listener.selected(selected); // snap seekbar even within the same pair
        invalidate();
    }

    void turn(int delta) {
        if (plan == null) return;
        int neighbor = plan.turn(selected, delta);
        if (validPage(neighbor)) jump(neighbor);
    }

    // Never present or bookmark a sheet with an undecoded half. The outgoing
    // sheet stays intact while the selected pair waits for its second bitmap.
    private Sheet sheet(int index, Sheet reuse) {
        if (!validPage(index)) return null;
        Bitmap first = listener.bitmap(index);
        if (first == null) return null;
        int other = plan.second(index);
        Bitmap second = other < 0 ? null : listener.bitmap(other);
        if (other >= 0 && second == null) return null;
        if (reuse != null && reuse.first == first && reuse.second == second) return reuse;
        return new Sheet(first, second);
    }

    private void presentSelection() {
        if (animator != null || dragging || (multitouch && pointer != -1) || getWidth() <= 0) {
            return;
        }
        Sheet next = sheet(selected, shown);
        if (next == null || (displayed == selected && shown == next)) return;
        if (shown == null || displayed == selected) {
            // Once settled, upgrade the preview in place without another turn.
            displayed = selected;
            shown = next;
            limitPan();
        } else {
            animateSlide(selected, next, 0f, true);
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (plan == null) return;
        presentSelection();
        if (shown == null) return;
        if (animator != null) {
            drawSlide(canvas, slideOffset, slidePage, slideSheet);
        } else if (dragging) {
            int neighbor = dragNeighbor();
            slideSheet = sheet(neighbor, slideSheet);
            drawSlide(canvas, dragOffset(neighbor, slideSheet), neighbor, slideSheet);
        } else {
            drawSheet(canvas, shown, 0f, zoom, panX, panY);
            if (displayed == selected) {
                listener.drawn(displayed);
                if (progressText != null && progressFits(progressText)) drawProgress(canvas);
            }
        }
    }

    // Portrait keeps the original margin-only rule. Landscape often has no
    // bottom margin: use a transient chip there instead of shrinking the artwork.
    private float progressHeight() {
        return Math.max(minMargin, progressMetrics.bottom - progressMetrics.top);
    }

    private boolean progressFits(String text) {
        float space = getHeight() - (float) Math.ceil(contentBottom);
        return zoom == 1f && pointer == -1 && (space >= progressHeight() || getWidth() > getHeight())
                && progressPaint.measureText(text) <= getWidth();
    }

    private void drawProgress(Canvas canvas) {
        float center = getWidth() / 2f;
        float top = (float) Math.ceil(contentBottom);
        float bottom = getHeight();
        if (bottom - top < progressHeight()) {
            bottom -= minMargin / 4f;
            top = bottom - progressHeight();
            float half = progressPaint.measureText(progressText) / 2f + minMargin / 2f;
            destination.set(center - half, top, center + half, bottom);
            canvas.drawRoundRect(destination, minMargin / 2f, minMargin / 2f, badge);
        }
        float baseline = (top + bottom - progressMetrics.top - progressMetrics.bottom) / 2f;
        canvas.drawText(progressText, center, baseline, progressPaint);
    }

    void showProgress(String text) {
        clearProgress();
        if (!progressFits(text)) return;
        progressText = text;
        postDelayed(hideProgress, 1200L);
    }

    void clearProgress() {
        if (progressText == null) return;
        progressText = null;
        removeCallbacks(hideProgress);
        invalidate();
    }

    private void drawSlide(Canvas canvas, float offset, int neighbor, Sheet preview) {
        drawSheet(canvas, shown, offset, 1f, 0f, 0f);
        if (preview != null) {
            drawSheet(canvas, preview, offset - turnOffset(neighbor), 1f, 0f, 0f);
        }
    }

    private void drawSheet(Canvas canvas, Sheet sheet, float left, float scale, float x, float y) {
        float spine = left + getWidth() / 2f + x;
        float centerY = getHeight() / 2f + y;
        int side = sheet.second == null ? 0 : (rtl ? 1 : -1);
        contentBottom = 0f;
        drawPage(canvas, sheet.first, spine, centerY, scale, side);
        if (sheet.second != null) drawPage(canvas, sheet.second, spine, centerY, scale, -side);
    }

    private void drawPage(Canvas canvas, Bitmap bitmap, float spine, float centerY, float scale, int side) {
        float factor = fit(bitmap, side != 0) * scale;
        float halfW = bitmap.getWidth() * factor / 2f;
        float halfH = bitmap.getHeight() * factor / 2f;
        // Both inside edges touch the same spine, including while zoomed or sliding.
        float centerX = spine + side * halfW;
        destination.set(centerX - halfW, centerY - halfH, centerX + halfW, centerY + halfH);
        contentBottom = Math.max(contentBottom, destination.bottom);
        canvas.drawBitmap(bitmap, null, destination, paint);
    }

    private float fit(Bitmap bitmap, boolean paired) {
        float width = paired ? getWidth() / 2f : getWidth();
        return Math.min(width / bitmap.getWidth(), (float) getHeight() / bitmap.getHeight());
    }

    private void limitPan() {
        if (shown == null || zoom <= 1f) {
            panX = panY = 0f;
            return;
        }
        boolean paired = shown.second != null;
        float factor = fit(shown.first, paired) * zoom;
        float height = shown.first.getHeight() * factor;
        float left = shown.first.getWidth() * factor / 2f;
        float right = left;
        if (paired) {
            float other = fit(shown.second, true) * zoom;
            float a = shown.first.getWidth() * factor, b = shown.second.getWidth() * other;
            left = rtl ? b : a;
            right = rtl ? a : b;
            height = Math.max(height, shown.second.getHeight() * other);
        }
        float rangeY = Math.max(0f, (height - getHeight()) / 2f);
        panX = clamp(panX, Math.min(0f, getWidth() / 2f - right),
                Math.max(0f, left - getWidth() / 2f));
        panY = clamp(panY, -rangeY, rangeY);
    }

    private void animateSlide(int neighbor, Sheet preview, float from, boolean commit) {
        if (from == 0f && !commit) return;
        slidePage = neighbor;
        slideSheet = preview;
        slideCommits = commit;
        slideOffset = from;
        float to = commit ? turnOffset(neighbor) : 0f;
        animator = ValueAnimator.ofFloat(from, to);
        animator.setDuration(200);
        animator.setInterpolator(new DecelerateInterpolator());
        animator.addUpdateListener(animation -> {
            slideOffset = (Float) animation.getAnimatedValue();
            invalidate();
        });
        animator.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator ended) {
                if (ended != animator) return;
                completeSlide();
            }
        });
        animator.start();
    }

    private void completeSlide() {
        if (slideCommits) {
            displayed = slidePage;
            shown = slideSheet;
            zoom = 1f;
            panX = panY = 0f;
        }
        animator = null;
        slideSheet = null;
        slideOffset = 0f;
        invalidate();
    }

    private void finishSlide() {
        ValueAnimator running = animator;
        if (running == null) return;
        completeSlide();
        running.cancel();
    }

    private int dragNeighbor() {
        return plan.turn(displayed, (dragDistance > 0f) == rtl ? 1 : -1);
    }

    private float turnOffset(int page) {
        return ((page > displayed) == rtl ? 1f : -1f) * getWidth();
    }

    private float dragOffset(int neighbor, Sheet preview) {
        float width = getWidth();
        if (preview != null) return clamp(dragDistance, -width, width);
        if (validPage(neighbor)) return 0f;
        return clamp(dragDistance * 0.22f, -width * 0.12f, width * 0.12f);
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        // A rotation can invalidate the gesture before its final UP arrives.
        if (plan == null || (action != MotionEvent.ACTION_DOWN && pointer == -1)) return true;
        if (action == MotionEvent.ACTION_DOWN) {
            clearProgress();
            releaseVelocity();
            velocity = VelocityTracker.obtain();
            pointer = event.getPointerId(0);
            downX = lastX = event.getX();
            downY = lastY = event.getY();
            moved = dragging = multitouch = false;
            dragDistance = 0f;
        } else if (action == MotionEvent.ACTION_POINTER_DOWN) {
            multitouch = moved = true;
            dragging = false;
            if (animator == null) slideSheet = null;
            invalidate();
        }
        if (velocity != null) velocity.addMovement(event);
        scaleDetector.onTouchEvent(event);
        switch (action) {
            case MotionEvent.ACTION_MOVE:
                if (event.getPointerCount() == 1) move(event);
                break;
            case MotionEvent.ACTION_POINTER_UP:
                int remaining = event.getActionIndex() == 0 ? 1 : 0;
                pointer = event.getPointerId(remaining);
                lastX = event.getX(remaining);
                lastY = event.getY(remaining);
                break;
            case MotionEvent.ACTION_UP:
                if (dragging) {
                    move(event);
                    releaseDrag(true);
                } else if (!moved && !multitouch) {
                    tap(event.getX());
                }
                endTouch();
                break;
            case MotionEvent.ACTION_CANCEL:
                if (dragging) releaseDrag(false);
                endTouch();
                break;
            default:
                break;
        }
        return true;
    }

    private void move(MotionEvent event) {
        int index = event.findPointerIndex(pointer);
        if (index < 0) return;
        float x = event.getX(index), y = event.getY(index);
        float dx = x - downX, dy = y - downY;
        boolean crossedSlop = Math.max(Math.abs(dx), Math.abs(dy)) > touchSlop;
        if (!moved && crossedSlop) {
            moved = true;
            if (zoom == 1f && shown != null && Math.abs(dx) > Math.abs(dy)) {
                finishSlide();
                dragging = true;
            }
        }
        if (zoom > 1f && moved) {
            panX += x - lastX;
            panY += y - lastY;
            limitPan();
            invalidate();
        } else if (dragging) {
            dragDistance = dx;
            invalidate();
        }
        lastX = x;
        lastY = y;
    }

    private void releaseDrag(boolean released) {
        int neighbor = dragNeighbor();
        boolean valid = validPage(neighbor);
        Sheet preview = sheet(neighbor, slideSheet);
        float offset = dragOffset(neighbor, preview);
        velocity.computeCurrentVelocity(1000);
        float speed = velocity.getXVelocity(pointer);
        boolean fling = Math.abs(dragDistance) > touchSlop * 2f
                && Math.abs(speed) >= flingSpeed && speed * dragDistance > 0f
                && Math.abs(speed) > Math.abs(velocity.getYVelocity(pointer));
        boolean turn = released && valid && (Math.abs(dragDistance) >= getWidth() * 0.18f || fling);
        if (turn) jump(neighbor);
        if (turn && preview != null) animateSlide(neighbor, preview, offset, true);
        else animateSlide(neighbor, preview, offset, false);
    }

    private void endTouch() {
        pointer = -1;
        dragging = false;
        if (animator == null) slideSheet = null;
        releaseVelocity();
        invalidate();
    }

    private void releaseVelocity() {
        if (velocity == null) return;
        velocity.recycle();
        velocity = null;
    }

    private void tap(float x) {
        float width = getWidth();
        if (x >= width / 4f && x <= width * 3f / 4f) {
            performClick();
        } else {
            boolean left = x < width / 4f;
            turn(left == rtl ? 1 : -1);
        }
    }

    @Override public boolean performClick() {
        super.performClick();
        listener.toggleControls();
        return true;
    }

    @Override protected void onDetachedFromWindow() {
        clearProgress();
        finishSlide();
        shown = null;
        endTouch();
        super.onDetachedFromWindow();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        listener.sizeChanged(w, h);
        limitPan();
    }

    private boolean validPage(int page) {
        return page >= 0 && page < count;
    }

    private int clampPage(int page) {
        return Math.max(0, Math.min(count - 1, page));
    }

    private static float clamp(float value, float low, float high) {
        return Math.max(low, Math.min(high, value));
    }
}
