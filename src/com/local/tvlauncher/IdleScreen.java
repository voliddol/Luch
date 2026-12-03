package com.local.tvlauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextClock;

import java.util.Collections;
import java.util.List;

/** Shared idle display for the home screen and the full-screen settings preview. */
final class IdleScreen extends FrameLayout {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Prefs prefs;
    private static final long SLIDE_MS = 12_000;
    private static final long SLIDE_FADE_MS = 1_500;

    private final FrameLayout slideBox;
    private final TextClock idleClock;
    private final Searchlight searchlight;
    private List<Uri> slides;
    private CancellationSignal slideReads;
    private String slideAlbum;
    private Runnable noPictures;
    private int slideIndex;
    private ImageView slideFront;
    private long slideStart;
    private boolean slidesOn;

    IdleScreen(Context c, Prefs prefs, ProjectorBeam beam) {
        super(c);
        this.prefs = prefs;
        setBackgroundColor(Ui.alpha(Color.BLACK, 0.97f));
        slideBox = new FrameLayout(c);
        addView(slideBox, new LayoutParams(-1, -1));
        idleClock = bigClock(c);
        addView(idleClock, new LayoutParams(-2, -2, Gravity.CENTER));
        searchlight = new Searchlight(c, prefs, beam);
        addView(searchlight, new LayoutParams(-1, -1));
    }

    void start() {
        start(null);
    }

    void start(Runnable onNoPictures) {
        stop();
        noPictures = onNoPictures;
        clockLayout(false);
        boolean search = prefs.idleMode() == Prefs.IDLE_SEARCH;
        idleClock.setVisibility(search ? GONE : VISIBLE);
        searchlight.setVisibility(search ? VISIBLE : GONE);
        if (search) searchlight.restart();
        if (prefs.idleMode() == Prefs.IDLE_SLIDES) startSlides();
    }

    @Override protected void onDetachedFromWindow() {
        stop();
        super.onDetachedFromWindow();
    }

    static TextClock bigClock(Context c) {
        TextClock clock = new TextClock(c);
        clock.setFormat24Hour("HH:mm");
        clock.setFormat12Hour("HH:mm");
        clock.setTextSize(96);
        clock.setTypeface(Ui.face(c, 200));
        clock.setTextColor(Ui.TEXT);
        return clock;
    }

    /** Big dim clock in the middle, or a smaller one in the corner over the photos. */
    private void clockLayout(boolean overPhotos) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) idleClock.getLayoutParams();
        if (overPhotos) {
            lp.gravity = Gravity.BOTTOM | Gravity.END;
            lp.setMargins(0, 0, Ui.dp(getContext(), 56), Ui.dp(getContext(), 40));
            idleClock.setTextSize(56);
            idleClock.setTextColor(Ui.alpha(Color.WHITE, 0.85f));
            idleClock.setShadowLayer(Ui.dp(getContext(), 12), 0, 0, Ui.alpha(Color.BLACK, 0.8f));
        } else {
            lp.gravity = Gravity.CENTER;
            lp.setMargins(0, 0, 0, 0);
            idleClock.setTextSize(96);
            idleClock.setTextColor(Ui.alpha(Ui.TEXT, 0.35f));
            idleClock.setShadowLayer(0, 0, 0, 0);
        }
        idleClock.setLayoutParams(lp);
    }

    // ----------------------------------------------------------- slideshow

    private void startSlides() {
        slidesOn = true;
        final CancellationSignal signal = new CancellationSignal();
        slideReads = signal;
        final String album = prefs.albumUri();
        slideAlbum = album;
        final Context app = getContext().getApplicationContext();
        new Thread(() -> {
            List<Uri> list = Wallpaper.slides(app, album, signal);
            if (signal.isCanceled()) return;
            Collections.shuffle(list);
            handler.post(() -> {
                if (signal.isCanceled()) return;
                if (list.isEmpty()) {
                    noSlides();
                    return;
                }
                slides = list;
                slideIndex = 0;
                nextSlide.run();
            });
        }, "slides").start();
    }

    void stop() {
        noPictures = null;
        slideAlbum = null;
        if (slideReads != null) {
            slideReads.cancel();
            slideReads = null;
        }
        slidesOn = false;
        slides = null;
        handler.removeCallbacks(nextSlide);
        handler.removeCallbacks(slideTick);
        slideBox.removeAllViews();
        slideFront = null;
    }

    private void noSlides() {
        Runnable inform = noPictures;
        stop();
        clockLayout(false);
        if (inform != null) inform.run();
    }

    /** Loads the next photo in the background and cross-fades it in over the current one. */
    private final Runnable nextSlide = new Runnable() {
        @Override public void run() {
            if (!slidesOn || slides == null || slides.isEmpty()) return;
            final CancellationSignal signal = slideReads;
            final String album = slideAlbum;
            final Uri photo = slides.get(slideIndex);
            final Context app = getContext().getApplicationContext();
            new Thread(() -> {
                Bitmap b = Wallpaper.decodeForScreen(app, photo, signal);
                boolean albumGone = b == null && !Wallpaper.albumAvailable(app, album, signal);
                handler.post(() -> {
                    if (signal.isCanceled()) {
                        if (b != null) b.recycle();
                        return;
                    }
                    if (b == null) {
                        slides.remove(slideIndex);
                        if (albumGone || slides.isEmpty()) {
                            noSlides();
                            return;
                        }
                        slideIndex %= slides.size();
                        handler.postDelayed(nextSlide, 200);
                        return;
                    }
                    slideIndex = (slideIndex + 1) % slides.size();
                    if (slideFront == null) handler.post(slideTick);
                    showSlide(b);
                    handler.postDelayed(nextSlide, SLIDE_MS);
                });
            }, "slide").start();
        }
    };

    private void showSlide(Bitmap b) {
        if (slideFront == null) clockLayout(true);
        final ImageView old = slideFront;
        ImageView v = new ImageView(getContext());
        v.setScaleType(ImageView.ScaleType.CENTER_CROP);
        BitmapDrawable picture = new BitmapDrawable(getResources(), b);
        picture.setDither(true);
        picture.setFilterBitmap(true);
        v.setImageDrawable(picture);
        v.setAlpha(0f);
        slideBox.addView(v, new FrameLayout.LayoutParams(-1, -1));
        slideFront = v;
        slideStart = SystemClock.uptimeMillis();
        v.animate().alpha(1f).setDuration(SLIDE_FADE_MS).withEndAction(new Runnable() {
            @Override public void run() {
                // Free the previous photo as soon as it is covered.
                if (old != null) slideBox.removeView(old);
            }
        }).start();
    }

    /** Slow zoom into the current photo, at the animation frame rate. */
    private final Runnable slideTick = new Runnable() {
        @Override public void run() {
            if (!slidesOn) return;
            if (slideFront != null) {
                float p = Math.min(1f, (SystemClock.uptimeMillis() - slideStart) / (float) (SLIDE_MS + SLIDE_FADE_MS));
                float s = 1f + 0.08f * p;
                slideFront.setScaleX(s);
                slideFront.setScaleY(s);
            }
            handler.postDelayed(this, 1000 / prefs.animFps());
        }
    };
}
