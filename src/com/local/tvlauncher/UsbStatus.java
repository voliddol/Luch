package com.local.tvlauncher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.DocumentsContract;
import android.text.format.Formatter;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Watches mounted removable volumes while the launcher is visible. */
final class UsbStatus {
    static final int READ_DRIVE = 23;
    private static final String DOCUMENTS = "com.android.externalstorage.documents";
    private final Activity activity;
    private final TextView button, detail, date, neighbor;
    private List<Drive> mounted = Collections.emptyList();
    private Drive pending;
    private AlertDialog chooser;
    private boolean active, registered;
    private int generation;
    private final Runnable refresh = this::refresh;
    private final BroadcastReceiver media = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (chooser != null) chooser.dismiss();
            queueRefresh();
        }
    };

    UsbStatus(Activity activity, TextView button, TextView detail, TextView date, TextView neighbor) {
        this.activity = activity;
        this.button = button;
        this.detail = detail;
        this.date = date;
        this.neighbor = neighbor;
        button.setVisibility(View.GONE);
        button.setOnFocusChangeListener((v, focused) -> {
            date.setVisibility(focused ? View.GONE : View.VISIBLE);
            detail.setVisibility(focused ? View.VISIBLE : View.GONE);
            if (focused) queueRefresh();
        });
        button.setOnClickListener(v -> choose());
    }

    void start() {
        if (active) return;
        active = true;
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_MEDIA_MOUNTED);
        f.addAction(Intent.ACTION_MEDIA_UNMOUNTED);
        f.addAction(Intent.ACTION_MEDIA_EJECT);
        f.addAction(Intent.ACTION_MEDIA_REMOVED);
        f.addAction(Intent.ACTION_MEDIA_BAD_REMOVAL);
        f.addDataScheme("file");
        try {
            activity.registerReceiver(media, f);
            registered = true;
        } catch (SecurityException ignored) {
            // Refresh on entry even if vendor firmware restricts media broadcasts.
        }
        refresh();
    }

    void stop() {
        active = false;
        generation++;
        button.removeCallbacks(refresh);
        if (chooser != null) chooser.dismiss();
        if (registered) {
            activity.unregisterReceiver(media);
            registered = false;
        }
    }

    private void queueRefresh() {
        if (!active) return;
        generation++;
        button.removeCallbacks(refresh);
        button.postDelayed(refresh, 150);
    }

    private void refresh() {
        final int token = ++generation;
        final Context app = activity.getApplicationContext();
        new Thread(() -> {
            List<Drive> result = new ArrayList<>();
            for (Drive drive : drives(app)) {
                String name = drive.label.toLowerCase(Locale.ROOT);
                // An arbitrary filesystem label may be all the TV reports for a flash drive.
                if (!name.startsWith("sd-карт") && !name.startsWith("sd card")) result.add(drive);
            }
            activity.runOnUiThread(() -> {
                if (!active || token != generation || activity.isDestroyed()) return;
                mounted = result;
                if (mounted.isEmpty()) {
                    if (button.isFocused()) neighbor.requestFocus();
                    button.setVisibility(View.GONE);
                } else {
                    Drive first = mounted.get(0);
                    String info = first.caption + (mounted.size() > 1 ? " · ещё " + (mounted.size() - 1) : "");
                    detail.setText(info);
                    button.setContentDescription("USB. " + info + ". Открыть папки");
                    button.setVisibility(View.VISIBLE);
                }
            });
        }, "Luch USB").start();
    }

    static final class Drive {
        final File root;
        final String label;
        final String id, caption;

        Drive(Context c, StorageVolume volume, File root) {
            this.root = root;
            id = volume.isPrimary() ? "primary" : volume.getUuid();
            String name = volume.getDescription(c);
            label = name == null || name.trim().isEmpty() ? "Съёмный накопитель" : name;
            String space;
            try {
                long bytes = root == null ? -1 : new StatFs(root.getPath()).getAvailableBytes();
                space = bytes < 0 ? "свободное место неизвестно" : Formatter.formatShortFileSize(c, bytes) + " свободно";
            } catch (IllegalArgumentException | SecurityException ignored) {
                space = "свободное место неизвестно";
            }
            caption = label + " · " + space;
        }
    }

    /** All mounted, physical removable volumes are also useful in the TV media picker. */
    static List<Drive> drives(Context c) {
        List<Drive> result = new ArrayList<>();
        try {
            StorageManager storage = c.getSystemService(StorageManager.class);
            if (storage == null) return result;
            for (StorageVolume volume : storage.getStorageVolumes()) {
                String state = volume.getState();
                if (!volume.isRemovable() || volume.isEmulated()
                        || !Environment.MEDIA_MOUNTED.equals(state) && !Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) continue;
                File path = Build.VERSION.SDK_INT >= 30 ? volume.getDirectory() : legacyRoot(c, storage, volume);
                result.add(new Drive(c, volume, path));
            }
        } catch (RuntimeException ignored) {
            // A disappearing mount must not interrupt the launcher.
        }
        return result;
    }

    private static File legacyRoot(Context c, StorageManager storage, StorageVolume volume) {
        if (volume.isPrimary()) return Environment.getExternalStorageDirectory();
        File standard = volume.getUuid() == null ? null : new File("/storage", volume.getUuid());
        if (standard != null && standard.isDirectory()) return standard;
        String suffix = "/Android/data/" + c.getPackageName() + "/files";
        for (File dir : c.getExternalFilesDirs(null)) {
            if (dir == null || !volume.equals(storage.getStorageVolume(dir))) continue;
            String path = dir.getAbsolutePath();
            if (path.endsWith(suffix)) return new File(path.substring(0, path.length() - suffix.length()));
        }
        return standard;
    }

    private void choose() {
        if (mounted.size() == 1) {
            open(mounted.get(0));
        } else if (!mounted.isEmpty()) {
            List<Drive> choices = mounted;
            String[] labels = new String[choices.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = choices.get(i).caption;
            chooser = new AlertDialog.Builder(activity).setTitle("USB-накопители")
                    .setItems(labels, (d, index) -> open(choices.get(index)))
                    .setNegativeButton("Назад", null).create();
            chooser.setOnDismissListener(d -> chooser = null);
            chooser.show();
        }
    }

    private void open(Drive drive) {
        if (Build.VERSION.SDK_INT >= 26 && drive.id != null) {
            Uri uri = DocumentsContract.buildRootUri(DOCUMENTS, drive.id);
            Intent files = new Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Root.MIME_TYPE_ITEM);
            try {
                ComponentName handler = files.resolveActivity(activity.getPackageManager());
                if (handler != null && !"com.android.tv.frameworkpackagestubs".equals(handler.getPackageName())) {
                    activity.startActivity(files);
                    return;
                }
            } catch (android.content.ActivityNotFoundException | SecurityException ignored) {
                // Fall back to the launcher's TV-friendly folder browser.
            }
        }
        if (drive.root == null) {
            message("Прошивка не сообщает путь к накопителю.");
        } else if (activity.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            MediaPicker.browseDrive(activity, drive.root, drive.label);
        } else {
            pending = drive;
            activity.requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, READ_DRIVE);
        }
    }

    void permissionResult(boolean granted) {
        Drive drive = pending;
        pending = null;
        if (!granted) message("Для просмотра папок накопителя нужен доступ к файлам.");
        else if (drive != null) MediaPicker.browseDrive(activity, drive.root, drive.label);
    }

    private void message(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }
}
