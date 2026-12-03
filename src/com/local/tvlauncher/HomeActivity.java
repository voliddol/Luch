package com.local.tvlauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextClock;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The home screen. Full-screen background (baked into one bitmap), clock and tab pills on top,
 * the focused app's logo and name in large type, and the favorites in a glass dock at the bottom.
 * The "Приложения" tab shows all apps as a grid, frequently used ones first.
 */
public class HomeActivity extends Activity {
    private static final String ROW_FAV = "fav";
    private static final String ROW_DOCK = "dock";     // dock showing all apps while there are no favorites
    private static final String ROW_OFTEN = "often";
    private static final String ROW_ALL = "all";
    private static final int TAB_HOME = 0;
    private static final int TAB_APPS = 1;
    private static final int OPEN_BLUETOOTH = 24;
    // PackageManager and the HOME role can still be settling when the first window appears.
    private static final int[] AUTOSTART_DELAYS_MS = {800, 2500, 7000, 15000};
    private int autostartAttempt;
    private boolean autostartQueued;
    private boolean resumedForAutostart;
    /** An app needs this many launches to show up under "Часто открываете". */
    private static final int OFTEN_MIN = 2;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Prefs prefs;

    private ImageView bannerBg;
    private ImageView kenBurns;
    private ImageView bakedView;
    private boolean bgReleased;
    private boolean hidden;
    private ProjectorBeam projectorBeam;
    private VideoWallpaper videoWallpaper;
    private Ambient ambient;
    private Ambient grainView;
    private TextView heroTitle;
    private LinearLayout heroChips;
    private TextView dockLabel;
    private LinearLayout dock;
    private HorizontalScrollView dockScroll;
    private View homePane;
    private ScrollView appsPane;
    private LinearLayout grid;
    private int gridWidthPx;
    private TextView appsTitle;
    private TextView pillHome;
    private TextView pillApps;
    private TextView pillSettings;
    private TextView network;
    private UsbStatus usbStatus;
    private TextView temperature;
    private boolean temperatureRunning;
    private int temperatureGeneration;
    private IdleScreen idleOverlay;

    private int tab = TAB_HOME;
    private List<Apps.App> apps = new ArrayList<>();
    private boolean dirty = true;
    private boolean loading;
    private boolean gridDirty = true;
    private boolean dimmed;
    private String focusTag;
    private boolean haveInstallTimes;
    private boolean fullAppList;
    private boolean restoreAfterLoad;
    private boolean initialTileFocusPending = true;
    private String movingComponent;
    private List<String> moveOrder;
    private TextView undoNotice;
    private String hiddenComponent, hiddenRow;
    private int hiddenFavoriteIndex;
    private final Runnable closeUndo = this::dismissUndo;
    private boolean leaving;
    private boolean recovering;
    private int themeOn;
    private long backgroundOn;
    private int marginOn;
    private int builtVersion = -1;
    private final Map<String, Drawable> softCache = new HashMap<>();
    private ConnectivityManager.NetworkCallback netCallback;

    private final BroadcastReceiver packagesChanged = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            dirty = true;
            softCache.clear();
            if (hasWindowFocus()) reload();
            // A TV can finish installing or enabling the chosen app after our boot retries.
            if (autostartAttempt == AUTOSTART_DELAYS_MS.length && i.getData() != null
                    && !Intent.ACTION_PACKAGE_REMOVED.equals(i.getAction())) {
                ComponentName selected = ComponentName.unflattenFromString(prefs.autostart());
                if (selected != null && selected.getPackageName().equals(i.getData().getSchemeSpecificPart())) {
                    autostartAttempt = 0;
                    scheduleAutostart();
                }
            }
        }
    };

    private final BroadcastReceiver unlocked = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            leaveBootScreen();
        }
    };

    /** Backup for the unlock broadcast: poll, so the boot screen can never get stuck. */
    private final Runnable unlockPoll = new Runnable() {
        @Override public void run() {
            if (prefs.userUnlocked()) leaveBootScreen(); else handler.postDelayed(this, 1000);
        }
    };

    private final Runnable idle = new Runnable() {
        @Override public void run() {
            dim();
        }
    };

    // =============================================================== lifecycle

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = new Prefs(this);
        if (prefs.selfDisabled()) {
            leaveFailedHome();
            return;
        }
        if (!prefs.beginHomeStart()) {
            leaveFailedHome();
            return;
        }
        ((App) getApplication()).startingHome = this;
        try {
            createHome();
        } catch (RuntimeException | LinkageError failure) {
            android.util.Log.e("TvLauncher", "Home failed during startup", failure);
            leaveFailedHome();
        }
    }

    // An in-flight HOME intent may still reach us after our component was disabled.
    private void leaveFailedHome() {
        recovering = true;
        finishStartup();
        // Recheck after unlock: some stock launchers are invisible during Direct Boot.
        prefs.setSelfDisabled(true);
        Intent target = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ComponentName resolved = target.resolveActivity(getPackageManager());
        if (resolved != null && !getPackageName().equals(resolved.getPackageName())
                && !resolved.getClassName().endsWith(".FallbackHome") && prefs.hasOtherHome()) {
            try {
                startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                finish();
                return;
            } catch (RuntimeException unavailable) {
                android.util.Log.w("TvLauncher", "Alternative HOME unavailable", unavailable);
            }
        }
        if (!prefs.userUnlocked()) {
            TextView waiting = new TextView(this);
            waiting.setText("Ожидание разблокировки Android");
            waiting.setGravity(Gravity.CENTER);
            setContentView(waiting);
            waitForUnlock();
            return;
        }
        Intent settings = Apps.deviceSettingsIntent(this);
        if (settings != null) {
            try {
                startActivity(settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                finish();
                return;
            } catch (RuntimeException unavailable) {
                android.util.Log.w("TvLauncher", "System settings unavailable", unavailable);
            }
        }
        startActivity(new Intent(this, SettingsActivity.class));
        finish();
    }

    private void finishStartup() {
        App app = (App) getApplication();
        if (app.startingHome == this) {
            app.startingHome = null;
            prefs.completeHomeStart();
        }
    }

    private void createHome() {
        themeOn = prefs.theme();
        Ui.apply(themeOn);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        setContentView(root);

        if (!prefs.userUnlocked()) {
            // Before unlock: background and a clock. Nothing here may touch credential-protected storage.
            try {
                showBootScreen(root);
            } catch (Throwable ignored) {
                // A plain black screen is fine too.
            }
            waitForUnlock();
            return;
        }

        projectorBeam = new ProjectorBeam(prefs);
        backgroundOn = prefs.backgroundStamp();
        addBackground(root, true);

        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        int m = marginOn = prefs.safeMargin();
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setClipChildren(false);
        page.setClipToPadding(false);
        page.setPadding(Ui.dp(this, 48) + w * m / 100, Ui.dp(this, 26) + h * m / 100,
                w * m / 100, Ui.dp(this, 22) + h * m / 100);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));

        page.addView(topBar());

        FrameLayout content = new FrameLayout(this);
        content.setClipChildren(false);
        content.setClipToPadding(false);
        homePane = homePane(root);
        appsPane = appsPane();
        content.addView(homePane, new FrameLayout.LayoutParams(-1, -1));
        content.addView(appsPane, new FrameLayout.LayoutParams(-1, -1));
        page.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));

        idleOverlay = new IdleScreen(this, prefs, projectorBeam);
        idleOverlay.setVisibility(View.GONE);
        idleOverlay.setAlpha(0f);
        root.addView(idleOverlay, new FrameLayout.LayoutParams(-1, -1));
        setTab(prefs.startTab(), false);

        // Show the last known apps at once; the fresh list is loaded in the background.
        List<Apps.App> cached = Apps.cached();
        if (cached != null) apps = cached;

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addDataScheme("package");
        registerReceiver(packagesChanged, f);
    }

    @Override
    protected void onDestroy() {
        finishStartup();
        super.onDestroy();
        try {
            unregisterReceiver(dock == null ? unlocked : packagesChanged);
        } catch (Exception ignored) {
        }
        setTemperatureRunning(false);
        handler.removeCallbacksAndMessages(null);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (recovering) return;
        hidden = false;
        if (network != null) watchNetwork(true);
        if (usbStatus != null) usbStatus.start();
    }

    @Override
    protected void onStop() {
        super.onStop();
        finishStartup();
        if (recovering) return;
        hidden = true;
        if (network != null) watchNetwork(false);
        if (usbStatus != null) usbStatus.stop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (recovering || dock == null) return;
        if (prefs.theme() != themeOn || prefs.backgroundStamp() != backgroundOn || prefs.safeMargin() != marginOn) {
            recreate();
            return;
        }
        // Rebuilding the tiles is the expensive part: do it only when something changed.
        if (!apps.isEmpty() && builtVersion != Prefs.version()) rebuild();
        if (dirty) reload();
        returnToLaunchedTile();
        if (hasWindowFocus() && initialTileFocusPending && !restoreAfterLoad) focusFirst();
        restoreBackground();
        wake();
        animate(true);
        resumedForAutostart = true;
        scheduleAutostart();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (recovering) return;
        if (moveOrder != null) finishMove(false);
        dismissUndo();
        resumedForAutostart = false;
        cancelAutostart();
        handler.removeCallbacks(idle);
        animate(false);
        if (idleOverlay != null) idleOverlay.stop();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (recovering) return;
        // A return from an app follows the tile; a second Home goes to the configured tab.
        focusTag = null;
        if (dock != null) {
            wake();
            if (moveOrder != null) finishMove(false);
            if (!returnToLaunchedTile()) {
                initialTileFocusPending = true;
                setTab(prefs.startTab(), true);
            }
        }
    }

    @Override
    public void onBackPressed() {
        if (moveOrder != null) { finishMove(false); return; }
        if (undoNotice != null) { undoHide(); return; }
        // Home screen: "Back" only leaves the apps grid.
        if (tab == TAB_APPS) setTab(TAB_HOME, true);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (idleOverlay != null) {
            if (dimmed) {
                // The first key only wakes the menu; it must not also open something.
                if (e.getAction() == KeyEvent.ACTION_UP) wake();
                return true;
            }
            restartIdleTimer();
        }
        if (moveOrder != null && handleMoveKey(e)) return true;
        return super.dispatchKeyEvent(e);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (idleOverlay != null) {
            if (dimmed) {
                if (event.getActionMasked() == MotionEvent.ACTION_UP) wake();
                return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) restartIdleTimer();
        }
        return super.dispatchTouchEvent(event);
    }

    private void leaveBootScreen() {
        if (leaving || isFinishing()) return;
        leaving = true;
        handler.removeCallbacks(unlockPoll);
        recreate();
    }

    private void waitForUnlock() {
        registerReceiver(unlocked, new IntentFilter(Intent.ACTION_USER_UNLOCKED));
        handler.postDelayed(unlockPoll, 1000);
    }


    // ============================================================== background

    /**
     * The background, bottom to top: the moving layer of the current mode (banner, animation or
     * the slowly zooming picture), then the baked picture or shades (see {@link Backdrop}), then
     * the optional film grain. On the boot screen ({@code async} false) nothing moves.
     */
    private void addBackground(FrameLayout root, boolean async) {
        int mode = prefs.background();
        if (mode == Wallpaper.BANNER) {
            bannerBg = new ImageView(this);
            bannerBg.setScaleType(ImageView.ScaleType.CENTER_CROP);
            bannerBg.setAlpha(0f);
            root.addView(bannerBg, new FrameLayout.LayoutParams(-1, -1));
        } else if (async && (mode == Wallpaper.BEAM || mode == Wallpaper.BOKEH)) {
            ambient = new Ambient(this, prefs.animFps(), mode == Wallpaper.BEAM ? projectorBeam : null,
                    mode == Wallpaper.BOKEH, false);
            root.addView(ambient, new FrameLayout.LayoutParams(-1, -1));
        } else if (async && mode == Wallpaper.VIDEO) {
            videoWallpaper = new VideoWallpaper(this, Uri.parse(prefs.videoUri()));
            root.addView(videoWallpaper, new FrameLayout.LayoutParams(-1, -1));
        } else if (mode == Wallpaper.IMAGE && prefs.kenBurns()) {
            kenBurns = new ImageView(this);
            kenBurns.setScaleType(ImageView.ScaleType.CENTER_CROP);
            kenBurns.setAlpha(0f);
            root.addView(kenBurns, new FrameLayout.LayoutParams(-1, -1));
            loadKenBurns(async);
        }
        if (mode != Wallpaper.BLACK) addBaked(root, async);
        if (async && prefs.grain()) {
            grainView = new Ambient(this, prefs.animFps(), null, false, true);
            root.addView(grainView, new FrameLayout.LayoutParams(-1, -1));
        }
    }

    private void loadKenBurns(boolean async) {
        if (!async) {
            Bitmap b = Wallpaper.load(this);
            if (b != null) {
                kenBurns.setImageDrawable(dithered(b));
                kenBurns.setAlpha(1f);
            }
            return;
        }
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override public void run() {
                final Bitmap b = Wallpaper.load(app);
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (b == null || isDestroyed() || bgReleased) return;
                        kenBurns.setImageDrawable(dithered(b));
                        kenBurns.animate().alpha(1f).setDuration(400).start();
                    }
                });
            }
        }, "kenburns").start();
    }

    /** Starts or stops everything that moves in the background. */
    private void animate(boolean on) {
        boolean run = on && !dimmed;
        if (videoWallpaper != null) videoWallpaper.setRunning(run);
        setTemperatureRunning(run && prefs.showTemperature());
        if (ambient != null) ambient.setRunning(run);
        if (grainView != null) grainView.setRunning(run);
        handler.removeCallbacks(kenBurnsTick);
        if (run && kenBurns != null) handler.post(kenBurnsTick);
    }

    /**
     * Slow zoom and pan at the animation frame rate (12 or 24 fps): one minute in, one minute out, drifting sideways.
     * Done by hand instead of with an animator, which would redraw at the full 60 fps.
     */
    private final Runnable kenBurnsTick = new Runnable() {
        @Override public void run() {
            if (kenBurns == null) return;
            long now = SystemClock.uptimeMillis();
            double t = now / 1000.0;
            float zoom = 1.06f + 0.06f * (float) Math.sin(t * 2 * Math.PI / 120);
            kenBurns.setScaleX(zoom);
            kenBurns.setScaleY(zoom);
            kenBurns.setTranslationX(kenBurns.getWidth() * 0.025f * (float) Math.sin(t * 2 * Math.PI / 170));
            kenBurns.setTranslationY(kenBurns.getHeight() * 0.015f * (float) Math.cos(t * 2 * Math.PI / 140));
            handler.postDelayed(this, 1000 / prefs.animFps());
        }
    };

    private void addBaked(FrameLayout root, boolean async) {
        final ImageView bg = new ImageView(this);
        bg.setScaleType(ImageView.ScaleType.FIT_XY);
        root.addView(bg, new FrameLayout.LayoutParams(-1, -1));
        bakedView = bg;
        loadBaked(bg, async);
    }

    private void loadBaked(final ImageView bg, boolean async) {
        if (!async) {
            Bitmap b = Backdrop.get(this, prefs);
            if (b != null) bg.setImageDrawable(dithered(b));
            return;
        }
        final Context app = getApplicationContext();
        final long started = SystemClock.uptimeMillis();
        new Thread(new Runnable() {
            @Override public void run() {
                final Bitmap b = Backdrop.get(app, prefs);
                handler.post(new Runnable() {
                    @Override public void run() {
                        if (b == null || isDestroyed() || bgReleased) return;
                        bg.setImageDrawable(dithered(b));
                        // Cached: appears at once. Freshly baked: a short fade instead of a pop.
                        if (SystemClock.uptimeMillis() - started > 120) {
                            bg.setAlpha(0f);
                            bg.animate().alpha(1f).setDuration(300).start();
                        }
                    }
                });
            }
        }, "backdrop").start();
    }

    /**
     * The system is short of memory while the home screen is hidden (a film is playing): drop the
     * background pictures. They come back when the home screen is shown again.
     * The bound key service keeps this process "running", so it gets the RUNNING_* levels rather
     * than BACKGROUND; both are handled.
     */
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        boolean pressure = level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL
                || level >= TRIM_MEMORY_BACKGROUND;
        if (pressure && hidden && dock != null && !bgReleased) {
            bgReleased = true;
            animate(false);
            if (idleOverlay != null) idleOverlay.stop();
            // A second HOME activity or a pending frame can still hold the shared bitmap.
            if (bakedView != null) bakedView.setImageDrawable(null);
            if (kenBurns != null) kenBurns.setImageDrawable(null);
            if (bannerBg != null) bannerBg.setImageDrawable(null);
            softCache.clear();
            Backdrop.release();
        }
    }

    private void restoreBackground() {
        if (!bgReleased) return;
        bgReleased = false;
        if (bakedView != null) loadBaked(bakedView, true);
        if (kenBurns != null) {
            kenBurns.setAlpha(0f);
            loadKenBurns(true);
        }
    }

    private BitmapDrawable dithered(Bitmap b) {
        BitmapDrawable d = new BitmapDrawable(getResources(), b);
        d.setDither(true);
        d.setFilterBitmap(true);
        return d;
    }

    /**
     * Soft version of a banner, made once per app: drawn into a 64x36 bitmap, box-blurred there,
     * then stretched with bilinear filtering. Cheap, and free of the GPU blur's stair-steps.
     */
    private Drawable softBanner(Apps.App app) {
        Drawable cached = softCache.get(app.component);
        if (cached != null) return cached;
        if (app.banner == null || app.banner.getConstantState() == null) return null;
        Bitmap small = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888);
        Drawable d = app.banner.getConstantState().newDrawable(getResources()).mutate();
        d.setBounds(0, 0, 64, 36);
        d.draw(new Canvas(small));
        Blur.box(small, 4, 3);
        BitmapDrawable soft = dithered(small);
        softCache.put(app.component, soft);
        return soft;
    }

    private void showBannerBackground(Apps.App app) {
        if (bannerBg == null) return;
        Drawable d = app == null ? null : softBanner(app);
        bannerBg.animate().cancel();
        if (d == null) {
            bannerBg.animate().alpha(0f).setDuration(250).start();
            return;
        }
        bannerBg.setImageDrawable(d);
        bannerBg.animate().alpha(0.45f).setDuration(350).start();
    }

    // ============================================================= boot screen

    private void showBootScreen(FrameLayout root) {
        try {
            addBackground(root, false);
        } catch (Throwable ignored) {
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.addView(IdleScreen.bigClock(this));
        TextView t = Ui.text(this, 16, Ui.TEXT_DIM, false);
        t.setText("Запуск системы…");
        box.addView(t);
        root.addView(box, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
    }

    private void restartIdleTimer() {
        handler.removeCallbacks(idle);
        if (moveOrder != null) return;
        int min = prefs.idleMinutes();
        if (min > 0 && hasWindowFocus()) handler.postDelayed(idle, min * 60_000L);
    }

    private void dim() {
        if (dimmed || idleOverlay == null) return;
        dimmed = true;
        animate(false);
        idleOverlay.start();
        idleOverlay.setVisibility(View.VISIBLE);
        idleOverlay.animate().alpha(1f).setDuration(1200).start();
    }

    private void wake() {
        if (idleOverlay == null) return;
        if (dimmed) {
            dimmed = false;
            if (idleOverlay != null) idleOverlay.stop();
            idleOverlay.animate().alpha(0f).setDuration(250).withEndAction(new Runnable() {
                @Override public void run() {
                    if (!dimmed) idleOverlay.setVisibility(View.GONE);
                }
            }).start();
            if (hasWindowFocus()) animate(true);
        }
        restartIdleTimer();
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (recovering) return;
        if (has) {
            if (dock != null && (dirty || prefs.newestFirst() && !haveInstallTimes)) reload();
            if (dock != null && restoreAfterLoad) returnToLaunchedTile();
            if (dock != null && initialTileFocusPending && !restoreAfterLoad) focusFirst();
            restartIdleTimer();
            scheduleAutostart();
            finishStartup();
        } else {
            handler.removeCallbacks(idle);
            cancelAutostart();
        }
    }

    // ================================================================= top bar

    private View topBar() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(0, 0, Ui.dp(this, 40), 0);
        header.addView(bar);
        TextClock time = new TextClock(this);
        time.setFormat24Hour("HH:mm");
        time.setFormat12Hour("HH:mm");
        time.setTextSize(30);
        time.setTypeface(Ui.face(this, 300));
        time.setTextColor(Ui.TEXT);
        time.setIncludeFontPadding(false);
        bar.addView(time);

        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(line);
        FrameLayout heading = new FrameLayout(this);
        LinearLayout.LayoutParams headingSpace = new LinearLayout.LayoutParams(0, -2, 1);
        headingSpace.setMargins(Ui.dp(this, 12), 0, Ui.dp(this, 4), 0);
        bar.addView(heading, headingSpace);
        TextClock date = new TextClock(this);
        date.setFormat24Hour("EEEE, d MMMM");
        date.setFormat12Hour("EEEE, d MMMM");
        date.setTextSize(13);
        date.setTypeface(Ui.face(this, 400));
        date.setTextColor(Ui.TEXT_DIM);
        date.setSingleLine(true);
        date.setEllipsize(TextUtils.TruncateAt.END);
        heading.addView(date);
        TextView driveInfo = Ui.text(this, 13, Ui.TEXT, false);
        driveInfo.setMaxLines(2);
        driveInfo.setEllipsize(TextUtils.TruncateAt.END);
        driveInfo.setVisibility(View.GONE);
        heading.addView(driveInfo);

        network = statusButton("Сеть");
        network.setOnClickListener(v -> openSystemSettings(false, Settings.ACTION_WIFI_SETTINGS,
                Settings.ACTION_WIRELESS_SETTINGS));
        line.addView(network);
        TextView bluetooth = statusButton("Bluetooth");
        bluetooth.setContentDescription("Открыть настройки Bluetooth");
        bluetooth.setOnClickListener(v -> openBluetoothSettings(true));
        line.addView(bluetooth);
        TextView usb = statusButton("USB");
        line.addView(usb);
        usbStatus = new UsbStatus(this, usb, driveInfo, date, bluetooth);
        temperature = Ui.text(this, 13, Ui.TEXT_DIM, false);
        temperature.setPadding(Ui.dp(this, 10), 0, 0, 0);
        temperature.setText("— °C");
        temperature.setVisibility(View.GONE);
        line.addView(temperature);

        pillHome = Ui.pill(this, "Главная");
        pillApps = Ui.pill(this, "Приложения");
        pillSettings = Ui.pill(this, "⚙");
        pillHome.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setTab(TAB_HOME, true); }
        });
        pillApps.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setTab(TAB_APPS, true); }
        });
        pillSettings.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(HomeActivity.this, SettingsActivity.class));
            }
        });
        for (TextView p : new TextView[]{pillHome, pillApps, pillSettings}) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(Ui.dp(this, 6), 0, 0, 0);
            bar.addView(p, lp);
        }
        return header;
    }

    private TextView statusButton(String name) {
        TextView button = Ui.text(this, 13, Ui.TEXT_DIM, false);
        button.setSingleLine(true);
        button.setText(name);
        button.setTextColor(statusColors(Ui.TEXT_DIM));
        button.setFocusable(true);
        button.setGravity(Gravity.CENTER);
        button.setPadding(Ui.dp(this, 8), Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 4));
        button.setBackground(Ui.focusable(this, Color.TRANSPARENT, Ui.alpha(Ui.ACCENT, 0.35f), 6));
        return button;
    }

    private android.content.res.ColorStateList statusColors(int normal) {
        return new android.content.res.ColorStateList(
                new int[][]{new int[]{android.R.attr.state_focused}, new int[]{}}, new int[]{Ui.TEXT, normal});
    }

    private void openBluetoothSettings(boolean mayRequest) {
        openSystemSettings(mayRequest, Settings.ACTION_BLUETOOTH_SETTINGS,
                "android.settings.BLUETOOTH_PAIRING_SETTINGS", "com.google.android.intent.action.CONNECT_INPUT");
    }

    private void openSystemSettings(boolean mayRequestBluetooth, String... actions) {
        boolean needsPermission = false;
        for (String action : actions) {
            Intent intent = new Intent(action);
            try {
                android.content.pm.ActivityInfo target = intent.resolveActivityInfo(getPackageManager(), 0);
                if (target == null || "com.android.tv.frameworkpackagestubs".equals(target.packageName)) continue;
                if (android.os.Build.VERSION.SDK_INT >= 31
                        && android.Manifest.permission.BLUETOOTH_CONNECT.equals(target.permission)
                        && checkSelfPermission(target.permission) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    needsPermission = true;
                    continue;
                }
                startActivity(intent);
                return;
            } catch (android.content.ActivityNotFoundException | SecurityException ignored) {
                // Some TV builds advertise a screen that ordinary activities cannot open.
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= 31 && mayRequestBluetooth && needsPermission) {
            requestPermissions(new String[]{android.Manifest.permission.BLUETOOTH_CONNECT}, OPEN_BLUETOOTH);
            return;
        }
        try {
            Intent settings = Apps.deviceSettingsIntent(this);
            if (settings != null) {
                startActivity(settings);
                return;
            }
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            // The component may have become unavailable since the query.
        }
        android.widget.Toast.makeText(this, "На устройстве нет доступного экрана настроек.",
                android.widget.Toast.LENGTH_LONG).show();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == UsbStatus.READ_DRIVE && usbStatus != null) {
            usbStatus.permissionResult(grants.length != 0 && grants[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
        }
        if (request == OPEN_BLUETOOTH) openBluetoothSettings(false);
    }

    /** Network type next to the date; a red dot when there is no connection. */
    private void watchNetwork(boolean on) {
        final ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return;
        if (!on) {
            if (netCallback != null) {
                try {
                    cm.unregisterNetworkCallback(netCallback);
                } catch (Exception ignored) {
                }
                netCallback = null;
            }
            return;
        }
        showNetwork(cm.getNetworkCapabilities(cm.getActiveNetwork()));
        netCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onCapabilitiesChanged(Network n, final NetworkCapabilities caps) {
                handler.post(new Runnable() { public void run() { showNetwork(caps); } });
            }

            @Override public void onLost(Network n) {
                handler.post(new Runnable() { public void run() { showNetwork(null); } });
            }
        };
        try {
            cm.registerDefaultNetworkCallback(netCallback);
        } catch (Exception ignored) {
            netCallback = null;
        }
    }

    private void showNetwork(NetworkCapabilities caps) {
        if (caps == null) {
            network.setText("●  Нет сети");
            network.setTextColor(statusColors(Color.rgb(255, 110, 110)));
            return;
        }
        String type = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "Ethernet"
                : caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "Wi-Fi" : "Сеть";
        boolean internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        network.setText("●  " + type + (internet ? "" : " · без интернета"));
        network.setTextColor(statusColors(internet ? Ui.TEXT_DIM : Color.rgb(255, 190, 90)));
    }

    private void setTemperatureRunning(boolean on) {
        if (temperature == null) return;
        temperature.setVisibility(prefs.showTemperature() ? View.VISIBLE : View.GONE);
        if (on == temperatureRunning) return;
        temperatureRunning = on;
        temperatureGeneration++;
        handler.removeCallbacks(pollTemperature);
        if (on) pollTemperature.run();
    }

    private final Runnable pollTemperature = new Runnable() {
        @Override public void run() {
            final int generation = temperatureGeneration;
            new Thread(() -> {
                ProjectorTemperature.Reading reading = ProjectorTemperature.read(getApplicationContext());
                handler.post(() -> {
                    if (!temperatureRunning || temperatureGeneration != generation || isDestroyed()) return;
                    temperature.setText(reading.displayText());
                    temperature.setContentDescription(reading.description());
                    handler.postDelayed(this, 60_000);
                });
            }, "projector-temperature").start();
        }
    };

    private void setTab(int t, boolean focus) {
        if (moveOrder != null && t != tab) finishMove(false);
        tab = t;
        homePane.setVisibility(t == TAB_HOME ? View.VISIBLE : View.GONE);
        appsPane.setVisibility(t == TAB_APPS ? View.VISIBLE : View.GONE);
        pillHome.setSelected(t == TAB_HOME);
        pillApps.setSelected(t == TAB_APPS);
        Ui.pillColor(pillHome);
        Ui.pillColor(pillApps);
        if (t == TAB_APPS) {
            if (gridDirty && !apps.isEmpty()) buildGrid();
            appsPane.scrollTo(0, 0);
        }
        if (focus) focusFirst();
    }

    // ================================================================ home tab

    private View homePane(FrameLayout root) {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setClipChildren(false);
        section.setClipToPadding(false);
        FrameLayout pane = new FrameLayout(this) {
            @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                super.onLayout(changed, left, top, right, bottom);
                if (!prefs.centerDock()) return;
                // Center the tiles in the screen, keeping their heading clear of the top bar.
                int[] location = new int[2];
                getLocationInWindow(location);
                int paneY = location[1];
                root.getLocationInWindow(location);
                int tileCenter = dockScroll.getTop() + dockScroll.getHeight() / 2;
                int idealTop = location[1] + root.getHeight() / 2 - paneY - tileCenter;
                int safeTop = Math.max(0, Math.min(idealTop, getHeight() - section.getHeight()));
                section.offsetTopAndBottom(safeTop - section.getTop());
            }
        };
        pane.setClipChildren(false);
        pane.addView(section, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        heroTitle = Ui.light(this, Math.min(52, Ui.heightDp(this) * 0.072f), Ui.TEXT);
        heroTitle.setSingleLine(true);
        heroTitle.setEllipsize(TextUtils.TruncateAt.END);
        heroTitle.setPadding(0, Ui.dp(this, 4), Ui.dp(this, 48), 0);
        section.addView(heroTitle);
        heroChips = new LinearLayout(this);
        heroChips.setOrientation(LinearLayout.HORIZONTAL);
        heroChips.setPadding(0, Ui.dp(this, 10), 0, 0);
        section.addView(heroChips);

        dockLabel = Ui.light(this, 20, Ui.TEXT);
        dockLabel.setPadding(0, Ui.dp(this, 28), 0, Ui.dp(this, 10));
        section.addView(dockLabel);

        // A plain row of tiles, aligned with the title; with many tiles it scrolls to the screen edge.
        dockScroll = new HorizontalScrollView(this);
        dockScroll.setHorizontalScrollBarEnabled(false);
        dockScroll.setClipChildren(false);
        dockScroll.setClipToPadding(false);
        dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setClipChildren(false);
        dock.setClipToPadding(false);
        // Room above and below for the focused tile, which grows by 10%.
        int pad = Ui.dp(this, 10);
        dock.setPadding(0, pad, 0, pad);
        dockScroll.addView(dock);
        LinearLayout.LayoutParams dockParams = new LinearLayout.LayoutParams(-1, -2);
        dockParams.rightMargin = Ui.dp(this, 48);
        section.addView(dockScroll, dockParams);
        return pane;
    }

    private void showHero(Apps.App app) {
        heroTitle.setText(app.label);
        if (heroChips.getVisibility() == View.GONE) return;
        heroChips.removeAllViews();
        List<String> chips = new ArrayList<>();
        if (Apps.HDMI.equals(app.component)) chips.add("Вход");
        else chips.add(app.leanback ? "ТВ-приложение" : "Приложение");
        if (Apps.sameAutostartApp(prefs.autostart(), app.component)) chips.add("Запуск при включении");
        for (String c : chips) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.setMargins(0, 0, Ui.dp(this, 8), 0);
            heroChips.addView(Ui.chip(this, c), lp);
        }
    }

    // ================================================================ apps tab

    private ScrollView appsPane() {
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipChildren(false);
        scroll.setClipToPadding(false);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setClipChildren(false);
        box.setClipToPadding(false);
        box.setPadding(0, Ui.dp(this, 24), Ui.dp(this, 48), Ui.dp(this, 24));
        appsTitle = Ui.light(this, 30, Ui.TEXT);
        appsTitle.setSingleLine(true);
        appsTitle.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(appsTitle, new LinearLayout.LayoutParams(0, -2, 1));
        TextView sort = Ui.pill(this, prefs.newestFirst() ? "Сначала новые" : "По алфавиту");
        sort.setContentDescription("Сортировка: " + sort.getText());
        sort.setOnClickListener(v -> {
            prefs.setNewestFirst(!prefs.newestFirst());
            sort.setText(prefs.newestFirst() ? "Сначала новые" : "По алфавиту");
            sort.setContentDescription("Сортировка: " + sort.getText());
            refreshSort();
        });
        heading.addView(sort);
        box.addView(heading);
        grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        box.addView(grid);
        grid.addOnLayoutChangeListener((v, left, top, right, bottom, ol, ot, or, ob) -> {
            if (right > left && right - left != gridWidthPx && tab == TAB_APPS && !apps.isEmpty()) {
                grid.post(() -> {
                    if (!isDestroyed() && grid.getWidth() != gridWidthPx) {
                        View focused = grid.findFocus();
                        boolean keepTouchFocus = focused != null && focused.isFocusableInTouchMode();
                        if (focused != null && focused.getTag() instanceof String) {
                            focusTag = (String) focused.getTag();
                        }
                        buildGrid();
                        if (!restoreFocus(keepTouchFocus) && (focused != null || initialTileFocusPending)) {
                            focusFirst(keepTouchFocus);
                        }
                    }
                });
            }
        });
        scroll.addView(box);
        return scroll;
    }

    // ================================================================== tiles

    /**
     * Loads the app list in the background. On a cold start with favorites, the favorites are
     * loaded first so the dock appears before all the other banners are read.
     */
    private void reload() {
        if (loading) return;
        loading = true;
        dirty = false;
        final boolean withDates = prefs.newestFirst();
        final Context app = getApplicationContext();
        final boolean cold = apps.isEmpty();
        final List<String> favs = prefs.favorites();
        new Thread(new Runnable() {
            @Override public void run() {
                if (cold && !favs.isEmpty()) {
                    final List<Apps.App> some = Apps.loadSome(app, favs);
                    handler.post(new Runnable() {
                        @Override public void run() {
                            if (!some.isEmpty() && apps.isEmpty() && !isDestroyed()) {
                                apps = some;
                                rebuild();
                            }
                        }
                    });
                }
                final List<Apps.App> list = Apps.load(app, withDates);
                handler.post(new Runnable() {
                    @Override public void run() {
                        loading = false;
                        if (isDestroyed()) return;
                        fullAppList = true;
                        haveInstallTimes = withDates;
                        boolean changed = !Apps.same(apps, list);
                        apps = list;
                        boolean repaired = repairFavorites();
                        if (builtVersion < 0 || changed || repaired) {
                            moveOrder = null;
                            movingComponent = null;
                            rebuild();
                        }
                        if (restoreAfterLoad && resumedForAutostart) returnToLaunchedTile();
                        if ((dirty || prefs.newestFirst() && !haveInstallTimes) && hasWindowFocus()) reload();
                    }
                });
            }
        }, "apps").start();
    }

    /** Refills the dock (and the grid if it is on screen), keeping the focus in place. */
    private void rebuild() {
        rebuild(true);
    }

    private void rebuild(boolean rememberFocus) {
        View focused = getCurrentFocus();
        boolean keepTouchFocus = focused != null && focused.isFocusableInTouchMode();
        boolean keepControl = rememberFocus && builtVersion >= 0 && focused != null
                && !(focused.getTag() instanceof String) && focused != pillHome && focused != pillApps;
        builtVersion = Prefs.version();
        if (rememberFocus && focused != null && focused.getTag() instanceof String) focusTag = (String) focused.getTag();

        Map<String, Apps.App> byComponent = new LinkedHashMap<>();
        for (Apps.App a : apps) byComponent.put(a.component, a);

        // Dock: favorites, or the most used apps until there are favorites.
        List<Apps.App> favs = new ArrayList<>();
        for (String c : moveOrder == null ? prefs.favorites() : moveOrder) {
            Apps.App a = byComponent.get(c);
            if (a != null) favs.add(a);
        }
        boolean noFavs = favs.isEmpty();
        List<Apps.App> dockApps = noFavs ? byUsage(visible()) : favs;
        if (prefs.hdmiTile()) {
            Apps.App hdmi = Apps.hdmi(this);
            if (hdmi != null) dockApps.add(hdmi);
        }
        dockLabel.setText(moveOrder != null ? "Переместить: стрелки · OK — сохранить · Назад — отменить"
                : noFavs ? "Приложения" : "Избранное");
        dock.removeAllViews();
        String row = noFavs ? ROW_DOCK : ROW_FAV;
        int columns = prefs.tilesPerRow();
        int gap = Ui.dp(this, TILE_GAP);
        int area = tileAreaWidth();
        boolean centered = prefs.centerDock();
        boolean twoRows = prefs.twoRows() && dockApps.size() > columns;
        boolean compactHeading = centered && twoRows;
        heroTitle.setVisibility(prefs.nameMode() != Prefs.NAMES_NONE ? View.VISIBLE : View.GONE);
        heroTitle.setTextSize(compactHeading ? 26 : Math.min(52, Ui.heightDp(this) * 0.072f));
        heroChips.setVisibility(prefs.nameMode() == Prefs.NAMES_ALL && !compactHeading ? View.VISIBLE : View.GONE);
        dockLabel.setPadding(0, Ui.dp(this, compactHeading ? 4 : 28), 0, Ui.dp(this, compactHeading ? 4 : 10));
        LinearLayout section = (LinearLayout) dockScroll.getParent();
        // The page reserves its left inset separately. Mirror it at the right of this section.
        section.setPadding(0, 0, Ui.dp(this, 48), 0);
        LinearLayout.LayoutParams scroll = (LinearLayout.LayoutParams) dockScroll.getLayoutParams();
        scroll.rightMargin = 0;
        int dockPixels = Math.max(columns, tilePixels(area, columns, gap) * (100 - 10 * prefs.dockSize()) / 100);
        scroll.width = prefs.dockSize() == 0 ? -1 : dockPixels + (columns - 1) * gap;
        scroll.gravity = centered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT;
        dockScroll.setLayoutParams(scroll);
        dockScroll.setFillViewport(centered);
        dock.setGravity(centered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT);
        heroTitle.setGravity(centered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT);
        heroTitle.setPadding(0, Ui.dp(this, 4), 0, 0);
        heroChips.setGravity(centered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT);
        dockLabel.setGravity(centered ? Gravity.CENTER_HORIZONTAL : Gravity.LEFT);
        if (twoRows) {
            dock.setOrientation(LinearLayout.VERTICAL);
            List<Apps.App> top = new ArrayList<>(), bottom = new ArrayList<>();
            for (int i = 0; i < dockApps.size(); i++) {
                (i / columns % 2 == 0 ? top : bottom).add(dockApps.get(i));
            }
            dock.addView(gridLine(top, row, dockPixels, centered), new LinearLayout.LayoutParams(-1, -2));
            dock.addView(gridLine(bottom, row, dockPixels, centered), new LinearLayout.LayoutParams(-1, -2));
        } else {
            dock.setOrientation(LinearLayout.HORIZONTAL);
            fill(dock, dockApps, row, dockPixels);
        }
        if (prefs.nameMode() == Prefs.NAMES_ALL && !dockApps.isEmpty()) showHero(dockApps.get(0));
        else heroTitle.setText("");

        // The grid is built only when its tab is open: less work on every return home.
        gridDirty = true;
        if (tab == TAB_APPS) buildGrid();

        if (initialTileFocusPending && !restoreAfterLoad) {
            focusFirst();
        } else if (!(keepControl && focused.isFocused()) && !restoreFocus(keepTouchFocus)) {
            focusFirst(keepTouchFocus);
        }
    }

    /** Gap between cards in a row, in dp. */
    private static final int TILE_GAP = 22;

    private int tileAreaWidth() {
        int screen = getWindow().getDecorView().getWidth();
        if (screen <= 0) screen = getResources().getDisplayMetrics().widthPixels;
        return screen - 2 * (Ui.dp(this, 48) + screen * prefs.safeMargin() / 100);
    }

    private static int tilePixels(int area, int columns, int gap) {
        return Math.max(columns, area - (columns - 1) * gap);
    }

    private List<Apps.App> visible() {
        Set<String> hidden = prefs.hidden();
        List<Apps.App> out = new ArrayList<>();
        for (Apps.App a : apps) if (!hidden.contains(a.component)) out.add(a);
        return out;
    }

    /** Rebind renamed launcher activities in place, preserving slots of temporarily unavailable apps. */
    private boolean repairFavorites() {
        List<String> saved = prefs.favorites();
        if (saved.isEmpty()) return false;
        Map<String, String> current = new HashMap<>();
        for (Apps.App a : apps) current.put(a.pkg(), a.component);
        List<String> repaired = new ArrayList<>(saved.size());
        for (String value : saved) {
            ComponentName old = ComponentName.unflattenFromString(value);
            String found = old == null ? null : current.get(old.getPackageName());
            String component = found == null ? value : found;
            if (!repaired.contains(component)) repaired.add(component);
        }
        if (saved.equals(repaired)) return false;
        prefs.setFavorites(repaired);
        return true;
    }

    private void launchTile(Apps.App app, String row) {
        if (Apps.launch(this, app)) prefs.setPendingTile(row + "|" + app.component);
    }

    private boolean returnToLaunchedTile() {
        String tag = prefs.pendingTile();
        int separator = tag.indexOf('|');
        if (separator < 0) {
            restoreAfterLoad = false;
            return false;
        }
        // During HOME delivery the app list can finish loading before the new window is shown.
        // Keep the pending tile until Android grants this window input focus.
        if (!hasWindowFocus()) {
            restoreAfterLoad = true;
            return true;
        }
        String row = tag.substring(0, separator);
        String component = tag.substring(separator + 1);
        boolean inApps = ROW_ALL.equals(row) || ROW_OFTEN.equals(row);
        setTab(inApps ? TAB_APPS : TAB_HOME, false);
        focusTag = row + "|" + component;
        boolean restored = restoreFocus(true);
        if (!restored && fullAppList && !inApps && !Apps.HDMI.equals(component)
                && !prefs.hidden().contains(component)) {
            for (Apps.App app : apps) {
                if (Apps.sameAutostartApp(component, app.component) && !prefs.hidden().contains(app.component)) {
                    setTab(TAB_APPS, false);
                    focusTag = ROW_ALL + "|" + app.component;
                    restored = restoreFocus(true);
                    break;
                }
            }
        }
        restoreAfterLoad = !restored && !fullAppList;
        if (restored) initialTileFocusPending = false;
        if (!restoreAfterLoad) prefs.setPendingTile("");
        if (!restored && !restoreAfterLoad) {
            focusTag = null;
            setTab(prefs.startTab(), true);
        }
        return true;
    }

    /** Most launched first; ties keep the alphabetical order. */
    private List<Apps.App> byUsage(List<Apps.App> list) {
        final Map<String, Integer> n = new HashMap<>();
        for (Apps.App a : list) n.put(a.component, prefs.launches(a.component));
        List<Apps.App> out = new ArrayList<>(list);
        Collections.sort(out, new Comparator<Apps.App>() {
            @Override public int compare(Apps.App a, Apps.App b) {
                return n.get(b.component) - n.get(a.component);
            }
        });
        return out;
    }

    private void refreshSort() {
        buildGrid();
        if (prefs.newestFirst() && !haveInstallTimes) reload();
    }

    private void buildGrid() {
        gridDirty = false;
        grid.removeAllViews();
        List<Apps.App> all = visible();
        gridWidthPx = grid.getWidth() > 0 ? grid.getWidth() : tileAreaWidth();
        int cols = prefs.tilesPerRow();
        int pixels = tilePixels(gridWidthPx, cols, Ui.dp(this, TILE_GAP));
        int limit = cols * (prefs.twoRows() ? 2 : 1);

        List<Apps.App> often = new ArrayList<>();
        if (prefs.newestFirst()) {
            // Stable sort keeps alphabetical order for equal or unavailable installation dates.
            Collections.sort(all, (a, b) -> Long.compare(b.firstInstallTime, a.firstInstallTime));
        } else {
            for (Apps.App a : byUsage(all)) {
                if (often.size() >= limit || prefs.launches(a.component) < OFTEN_MIN) break;
                often.add(a);
            }
        }
        if (!often.isEmpty()) {
            grid.addView(gridCaption("Часто открываете"));
            for (int i = 0; i < often.size(); i += cols) {
                addGridRow(often, i, cols, ROW_OFTEN, pixels);
            }
            grid.addView(gridCaption("Все приложения · " + all.size()));
        }
        appsTitle.setText("Все приложения · " + all.size());
        for (int i = 0; i < all.size(); i += cols) {
            addGridRow(all, i, cols, ROW_ALL, pixels);
        }
    }

    private void addGridRow(List<Apps.App> apps, int start, int cols, String section, int pixels) {
        LinearLayout line = gridLine(apps.subList(start, Math.min(start + cols, apps.size())), section, pixels, false);
        grid.addView(line);
    }

    private TextView gridCaption(String s) {
        TextView t = Ui.caption(this, s);
        t.setTextColor(Ui.TEXT_DIM);
        t.setPadding(0, Ui.dp(this, 16), 0, 0);
        return t;
    }

    private LinearLayout gridLine(List<Apps.App> list, String row, int pixels, boolean centered) {
        LinearLayout line = new LinearLayout(this);
        line.setOrientation(LinearLayout.HORIZONTAL);
        line.setClipChildren(false);
        line.setClipToPadding(false);
        if (centered) line.setGravity(Gravity.CENTER_HORIZONTAL);
        line.setPadding(0, Ui.dp(this, 11), 0, Ui.dp(this, 11));
        fill(line, list, row, pixels);
        return line;
    }

    private void fill(LinearLayout line, List<Apps.App> list, final String row, int pixels) {
        final boolean inGrid = ROW_ALL.equals(row) || ROW_OFTEN.equals(row);
        int cols = prefs.tilesPerRow(), gapPx = Ui.dp(this, TILE_GAP);
        float density = getResources().getDisplayMetrics().density;
        final int nameMode = prefs.nameMode();
        for (int i = 0; i < list.size(); i++) {
            final Apps.App a = list.get(i);
            int width = pixels / cols + (i % cols < pixels % cols ? 1 : 0);
            int tileH = Math.max(1, Math.round(width * 9f / 16f / density));
            View card = Ui.tile(this, a, tileH, nameMode != Prefs.NAMES_ALL, new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean has) {
                    if (!has) {
                        if (v.isFocusableInTouchMode()) v.setFocusableInTouchMode(false);
                        if (nameMode == Prefs.NAMES_FOCUSED) {
                            if (inGrid) appsTitle.setText("Все приложения");
                            else heroTitle.setText("");
                        }
                        return;
                    }
                    if (nameMode != Prefs.NAMES_NONE) {
                        if (inGrid) appsTitle.setText(a.label);
                        else showHero(a);
                    }
                    showBannerBackground(a);
                }
            });
            card.setTag(row + "|" + a.component);
            card.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (moveOrder != null) {
                        if (!movingComponent.equals(a.component)) moveOnto(a.component);
                        else finishMove(true);
                    } else {
                        launchTile(a, row);
                    }
                }
            });
            card.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    if (moveOrder == null) showOptions(a, row);
                    return true;
                }
            });
            card.setOnKeyListener(new View.OnKeyListener() {
                @Override public boolean onKey(View v, int keyCode, KeyEvent e) {
                    if (!inGrid && moveOrder == null && e.getAction() == KeyEvent.ACTION_DOWN
                            && (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP)) {
                        View target = verticalNeighbor(v, keyCode, false);
                        if (target != null) return target.requestFocus();
                    }
                    if (keyCode == KeyEvent.KEYCODE_MENU && e.getAction() == KeyEvent.ACTION_UP) {
                        showOptions(a, row);
                        return true;
                    }
                    return false;
                }
            });
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) card.getLayoutParams();
            lp.width = width;
            lp.height = Math.round(lp.width * 9f / 16f);
            lp.setMargins(0, 0, i + 1 < list.size() ? gapPx : 0, 0);
            line.addView(card, lp);
        }
    }

    private boolean restoreFocus(boolean allowTouchFocus) {
        if (focusTag == null) return false;
        boolean inGrid = focusTag.startsWith(ROW_ALL + "|") || focusTag.startsWith(ROW_OFTEN + "|");
        View pane = inGrid ? appsPane : homePane;
        if (pane.getVisibility() != View.VISIBLE) return false;
        View v = pane.findViewWithTag(focusTag);
        if (v == null) {
            // Follow an app across sections and after an update renames its launcher activity.
            String comp = focusTag.substring(focusTag.indexOf('|') + 1);
            for (Apps.App app : apps) {
                if (Apps.sameAutostartApp(comp, app.component)) {
                    comp = app.component;
                    break;
                }
            }
            for (String r : inGrid ? new String[]{ROW_ALL, ROW_OFTEN} : new String[]{ROW_FAV, ROW_DOCK}) {
                v = pane.findViewWithTag(r + "|" + comp);
                if (v != null) break;
            }
        }
        return v != null && requestTileFocus(v, allowTouchFocus);
    }

    private static boolean requestTileFocus(View tile, boolean allowTouchFocus) {
        if (!allowTouchFocus || tile.isFocusableInTouchMode()) return tile.requestFocus();
        // The selected tile keeps focus if Android enters touch mode as the window opens.
        // Its focus listener clears the flag when focus moves to another view.
        tile.setFocusableInTouchMode(true);
        if (tile.requestFocus()) return true;
        tile.setFocusableInTouchMode(false);
        return false;
    }

    private View verticalNeighbor(View tile, int key, boolean onlyFavorites) {
        if (dock.getOrientation() != LinearLayout.VERTICAL || !(tile.getParent() instanceof LinearLayout)) return null;
        LinearLayout from = (LinearLayout) tile.getParent();
        int index = dock.indexOfChild(from);
        if (index < 0) return null;
        int next = index + (key == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
        if (next < 0 || next >= dock.getChildCount()) return null;
        LinearLayout to = (LinearLayout) dock.getChildAt(next);
        int count = to.getChildCount();
        if (onlyFavorites && count > 0 && (ROW_FAV + "|" + Apps.HDMI).equals(to.getChildAt(count - 1).getTag())) count--;
        return count > 0 ? to.getChildAt(Math.min(from.indexOfChild(tile), count - 1)) : null;
    }

    private void startMove(String component) {
        dismissUndo();
        moveOrder = prefs.favorites();
        movingComponent = component;
        handler.removeCallbacks(idle);
        focusTag = ROW_FAV + "|" + component;
        rebuild(false);
    }

    private boolean handleMoveKey(KeyEvent event) {
        int key = event.getKeyCode();
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BUTTON_A:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_BUTTON_B:
                if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled())
                    finishMove(key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_ESCAPE && key != KeyEvent.KEYCODE_BUTTON_B);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (event.getAction() != KeyEvent.ACTION_DOWN) return true;
                View tile = dock.findViewWithTag(ROW_FAV + "|" + movingComponent);
                if (tile == null || !(tile.getParent() instanceof LinearLayout)) return true;
                View target;
                if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                    target = verticalNeighbor(tile, key, true);
                } else {
                    LinearLayout line = (LinearLayout) tile.getParent();
                    int column = line.indexOfChild(tile) + (key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                    target = column >= 0 && column < line.getChildCount() ? line.getChildAt(column) : null;
                }
                if (target != null) moveOnto(((String) target.getTag()).substring(ROW_FAV.length() + 1));
                return true;
            case KeyEvent.KEYCODE_MENU:
            case KeyEvent.KEYCODE_TAB:
                return true;
            default:
                return false;
        }
    }

    private void moveOnto(String component) {
        int target = moveOrder.indexOf(component);
        if (target < 0 || movingComponent.equals(component)) return;
        moveOrder.remove(movingComponent);
        moveOrder.add(target, movingComponent);
        focusTag = ROW_FAV + "|" + movingComponent;
        rebuild(false);
    }

    private void finishMove(boolean save) {
        if (save && !moveOrder.equals(prefs.favorites())) prefs.setFavorites(moveOrder);
        focusTag = ROW_FAV + "|" + movingComponent;
        moveOrder = null;
        movingComponent = null;
        rebuild(false);
        restartIdleTimer();
    }

    private void focusFirst() {
        focusFirst(false);
    }

    private void focusFirst(boolean keepTouchFocus) {
        View first = findFirstCard(tab == TAB_APPS ? grid : dock);
        if (first != null) {
            boolean initial = initialTileFocusPending && !restoreAfterLoad;
            if (requestTileFocus(first, keepTouchFocus || initial) && initial && hasWindowFocus()) {
                initialTileFocusPending = false;
            }
            if (tab == TAB_HOME) dockScroll.scrollTo(0, 0);
        } else {
            (tab == TAB_APPS ? pillApps : pillHome).requestFocus();
        }
    }

    private static View findFirstCard(View v) {
        if (v.getTag() instanceof String && v.isFocusable()) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findFirstCard(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    // ================================================================ options

    private void showOptions(final Apps.App a, final String row) {
        final boolean hdmi = Apps.HDMI.equals(a.component);
        final boolean fav = prefs.isFavorite(a.component);
        final boolean auto = Apps.sameAutostartApp(prefs.autostart(), a.component);
        final boolean inGrid = ROW_ALL.equals(row) || ROW_OFTEN.equals(row);

        final List<String> labels = new ArrayList<>();
        final List<Runnable> actions = new ArrayList<>();

        labels.add("Открыть");
        actions.add(() -> launchTile(a, row));

        if (!hdmi) {
            labels.add(fav ? "Убрать из избранного" : "Добавить в избранное");
            actions.add(new Runnable() { public void run() {
                if (fav) prefs.removeFavorite(a.component); else prefs.addFavorite(a.component);
                focusTag = (inGrid ? row : ROW_FAV) + "|" + a.component;
                rebuild(false);
            } });
        }
        if (fav && ROW_FAV.equals(row)) {
            labels.add("Переместить");
            actions.add(() -> startMove(a.component));
        }
        if (hdmi) {
            labels.add("Убрать плитку HDMI");
            actions.add(new Runnable() { public void run() {
                prefs.setHdmiTile(false);
                focusTag = null;
                rebuild(false);
            } });
        }
        labels.add(auto ? "Не запускать при включении" : "Запускать при включении проектора");
        actions.add(new Runnable() { public void run() {
            prefs.setAutostart(auto ? "" : a.component);
            if (!inGrid) showHero(a);
        } });
        if (!hdmi) {
            labels.add("Скрыть из списка");
            actions.add(new Runnable() { public void run() {
                dismissUndo();
                hiddenComponent = a.component;
                hiddenRow = row;
                hiddenFavoriteIndex = prefs.favorites().indexOf(a.component);
                prefs.setHidden(a.component, true);
                focusTag = null;
                rebuild(false);
                showUndo();
            } });
            labels.add("О приложении");
            actions.add(new Runnable() { public void run() {
                try {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + a.pkg())));
                } catch (Exception ignored) {
                }
            } });
        }

        new AlertDialog.Builder(this)
                .setTitle(a.label)
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        actions.get(which).run();
                    }
                })
                .show();
    }

    private void showUndo() {
        FrameLayout content = findViewById(android.R.id.content);
        undoNotice = Ui.text(this, 17, Ui.TEXT, true);
        undoNotice.setText("Приложение скрыто · Назад — отменить");
        undoNotice.setBackground(Ui.rounded(this, Ui.CARD, 10));
        int p = Ui.dp(this, 12);
        undoNotice.setPadding(2 * p, p, 2 * p, p);
        undoNotice.setOnClickListener(v -> undoHide());
        undoNotice.setFocusable(false);
        undoNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = p + getResources().getDisplayMetrics().heightPixels * prefs.safeMargin() / 100;
        content.addView(undoNotice, lp);
        handler.postDelayed(closeUndo, 6000);
    }

    private void dismissUndo() {
        handler.removeCallbacks(closeUndo);
        if (undoNotice != null) {
            ((ViewGroup) undoNotice.getParent()).removeView(undoNotice);
            undoNotice = null;
        }
        hiddenComponent = null;
    }

    private void undoHide() {
        if (hiddenComponent == null) return;
        prefs.setHidden(hiddenComponent, false, hiddenFavoriteIndex);
        focusTag = hiddenRow + "|" + hiddenComponent;
        dismissUndo();
        rebuild(false);
    }

    // ============================================================== autostart

    private void scheduleAutostart() {
        if (!resumedForAutostart || !hasWindowFocus() || autostartQueued
                || autostartAttempt == AUTOSTART_DELAYS_MS.length
                || prefs.autostart().isEmpty() || prefs.autostartHandled() || prefs.selfDisabled()) return;
        autostartQueued = true;
        handler.postDelayed(autostart, AUTOSTART_DELAYS_MS[autostartAttempt]);
    }

    private void cancelAutostart() {
        handler.removeCallbacks(autostart);
        autostartQueued = false;
    }

    private final Runnable autostart = new Runnable() {
        @Override public void run() {
            autostartQueued = false;
            String selected = prefs.autostart();
            if (!resumedForAutostart || !hasWindowFocus() || selected.isEmpty()
                    || prefs.autostartHandled() || prefs.selfDisabled()) return;
            autostartAttempt++;
            if (prefs.isSetUp() && Apps.launchOnBoot(HomeActivity.this, selected)) {
                prefs.markAutostartHandled();
            } else {
                scheduleAutostart();
            }
        }
    };
}
