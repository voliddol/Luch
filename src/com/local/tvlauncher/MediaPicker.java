package com.local.tvlauncher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.database.Cursor;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.os.CancellationSignal;
import android.os.Environment;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Shared system and remote-friendly file selection for wallpapers and slideshows. */
final class MediaPicker {
    enum Mode {
        VIDEO("Видео для фона"), IMAGE("Картинка для фона"), ALBUM("Папка слайд-шоу"), BROWSE("Папки");
        final String title;
        Mode(String title) { this.title = title; }
    }
    static final int READ_VIDEO = 11, OPEN_VIDEO = 12, READ_IMAGE = 13, OPEN_IMAGE = 14,
            READ_ALBUM = 15, OPEN_ALBUM = 16, READ_DEFAULT_ALBUM = 17;
    private static final int READ_GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private final Activity activity;
    private final Prefs prefs;
    private final Runnable refresh;

    MediaPicker(Activity activity, Prefs prefs, Runnable refresh) {
        this.activity = activity;
        this.prefs = prefs;
        this.refresh = refresh;
    }

    void open(Mode mode) {
        boolean album = mode == Mode.ALBUM;
        Intent files = new Intent(album ? Intent.ACTION_OPEN_DOCUMENT_TREE : Intent.ACTION_OPEN_DOCUMENT);
        if (!album) files.setType(mode == Mode.VIDEO ? "video/*" : "image/*").addCategory(Intent.CATEGORY_OPENABLE);
        files.putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .addFlags(READ_GRANT | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        ComponentName picker = files.resolveActivity(activity.getPackageManager());
        boolean system = picker != null && !"com.android.tv.frameworkpackagestubs".equals(picker.getPackageName());
        if (!system && !album) {
            requestFolders(mode);
            return;
        }
        List<String> choices = new ArrayList<>();
        if (album) choices.add("Стандартные папки");
        if (system) choices.add("Файлы Android");
        choices.add("Папки устройства и USB");
        new AlertDialog.Builder(activity).setTitle(mode.title)
                .setItems(choices.toArray(new String[0]), (d, which) -> {
                    if (album && which == 0) {
                        requestDefaultAlbum();
                    } else if (which == choices.size() - 1) {
                        requestFolders(mode);
                    } else {
                        try {
                            int code = album ? OPEN_ALBUM : mode == Mode.IMAGE ? OPEN_IMAGE : OPEN_VIDEO;
                            activity.startActivityForResult(files, code);
                        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
                            requestFolders(mode);
                        }
                    }
                }).setNegativeButton("Отмена", null).show();
    }

    boolean documentResult(int code, int result, Intent data) {
        Mode mode;
        switch (code) {
            case OPEN_VIDEO: mode = Mode.VIDEO; break;
            case OPEN_IMAGE: mode = Mode.IMAGE; break;
            case OPEN_ALBUM: mode = Mode.ALBUM; break;
            default: return false;
        }
        if (result == Activity.RESULT_OK && data != null && data.getData() != null) {
            Uri uri = data.getData();
            if (ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())) {
                if (mode == Mode.ALBUM) readAlbum(uri);
                else selectMedia(mode, uri);
            } else {
                message("Выберите файл или папку на устройстве либо на USB.");
            }
        }
        return true;
    }

    private void requestFolders(Mode mode) {
        if (activity.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            folders(mode);
        } else {
            int code = mode == Mode.IMAGE ? READ_IMAGE : mode == Mode.ALBUM ? READ_ALBUM : READ_VIDEO;
            activity.requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, code);
        }
    }

    private void requestDefaultAlbum() {
        if (activity.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            applyAlbum(null, "Стандартные папки");
        } else {
            activity.requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE}, READ_DEFAULT_ALBUM);
        }
    }

    boolean storageResult(int code, boolean granted) {
        Mode mode;
        switch (code) {
            case READ_VIDEO: mode = Mode.VIDEO; break;
            case READ_IMAGE: mode = Mode.IMAGE; break;
            case READ_ALBUM: mode = Mode.ALBUM; break;
            case READ_DEFAULT_ALBUM:
                if (granted) applyAlbum(null, "Стандартные папки");
                else message("Для стандартных папок нужен доступ к файлам.");
                return true;
            default: return false;
        }
        if (granted) folders(mode);
        else message("Для просмотра папок устройства нужен доступ к файлам.");
        return true;
    }

    private static final class Entry {
        final File file;
        final String label;
        final boolean directory;

        Entry(File file, String label, boolean directory) {
            this.file = file;
            this.label = label;
            this.directory = directory;
        }
    }

    private void folders(Mode mode) {
        read("Открываю папки…", "Не удалось открыть папки устройства.", signal -> {
            List<Entry> roots = new ArrayList<>();
            addRoot(roots, Environment.getExternalStorageDirectory(), "Внутренняя память");
            addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Загрузки");
            String type = mode == Mode.VIDEO ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES;
            addRoot(roots, Environment.getExternalStoragePublicDirectory(type), mode == Mode.VIDEO ? "Видео" : "Изображения");
            addRoot(roots, Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Камера");
            for (UsbStatus.Drive drive : UsbStatus.drives(activity)) addRoot(roots, drive.root, drive.label);
            return roots;
        }, roots -> {
            AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle("Папки устройства и USB")
                    .setNegativeButton("Отмена", null);
            if (roots.isEmpty()) {
                dialog.setMessage("Нет доступных папок. Проверьте подключение накопителя.");
            } else {
                dialog.setItems(labels(roots), (d, index) -> {
                    Entry root = roots.get(index);
                    browse(mode, root, root.file);
                });
            }
            dialog.show();
        });
    }

    static void browseDrive(Activity activity, File root, String label) {
        new MediaPicker(activity, null, null).browse(Mode.BROWSE, new Entry(root, label, true), root);
    }

    private static void addRoot(List<Entry> roots, File dir, String label) {
        if (dir != null && dir.isDirectory() && dir.canRead()) roots.add(new Entry(dir, label, true));
    }

    private void browse(Mode mode, Entry root, File dir) {
        read("Открываю папку…", "Папка недоступна. Проверьте подключение накопителя.", signal -> {
            File[] files = dir.listFiles();
            if (files == null) throw new IOException("Unreadable directory");
            List<Entry> entries = new ArrayList<>();
            for (File file : files) {
                signal.throwIfCanceled();
                if (file.isHidden()) continue;
                boolean folder = file.isDirectory();
                boolean accepted = mode == Mode.BROWSE || (mode == Mode.IMAGE && Wallpaper.isPicture(file.getName()))
                        || (mode == Mode.VIDEO && isVideoName(file.getName()));
                if (folder || (accepted && file.isFile())) {
                    entries.add(new Entry(file, file.getName() + (folder ? "/" : ""), folder));
                }
            }
            entries.sort((a, b) -> a.directory == b.directory
                    ? a.label.compareToIgnoreCase(b.label) : (a.directory ? -1 : 1));
            return entries;
        }, entries -> {
            Runnable back = () -> {
                if (!dir.equals(root.file)) browse(mode, root, dir.getParentFile());
                else if (mode != Mode.BROWSE) folders(mode);
            };
            String title = dir.equals(root.file) ? root.label : dir.getName();
            AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle(title)
                    .setNeutralButton("Назад", (d, which) -> back.run())
                    .setOnCancelListener(d -> back.run()).setNegativeButton("Закрыть", null);
            if (mode == Mode.ALBUM) {
                dialog.setPositiveButton("Выбрать эту папку", (d, which) -> {
                    Uri selected = Uri.fromFile(dir);
                    read("Проверяю папку…", "Папка недоступна. Проверьте подключение накопителя.",
                            signal -> Wallpaper.albumAvailable(activity, selected.toString(), signal) ? title : null,
                            label -> applyAlbum(selected, label));
                });
            }
            if (entries.isEmpty()) {
                dialog.setMessage(mode == Mode.ALBUM ? "Вложенных папок нет." : "Подходящих файлов и папок нет.");
            } else if (mode == Mode.BROWSE) {
                android.widget.ArrayAdapter<String> items = new android.widget.ArrayAdapter<String>(activity,
                        android.R.layout.select_dialog_item, labels(entries)) {
                    @Override public boolean areAllItemsEnabled() { return false; }
                    @Override public boolean isEnabled(int position) { return entries.get(position).directory; }
                };
                dialog.setAdapter(items, (d, index) -> browse(mode, root, entries.get(index).file));
            } else {
                dialog.setItems(labels(entries), (d, index) -> {
                    Entry entry = entries.get(index);
                    if (entry.directory) browse(mode, root, entry.file);
                    else selectMedia(mode, Uri.fromFile(entry.file));
                });
            }
            dialog.show();
        });
    }

    private static String[] labels(List<Entry> entries) {
        String[] result = new String[entries.size()];
        for (int i = 0; i < entries.size(); i++) result[i] = entries.get(i).label;
        return result;
    }

    private static boolean isVideoName(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        switch (name.substring(dot + 1).toLowerCase(Locale.ROOT)) {
            case "mp4": case "m4v": case "mkv": case "mov": case "webm": case "avi":
            case "3gp": case "3gpp": case "3g2": case "ts": case "mts": case "m2ts":
            case "mpg": case "mpeg": case "vob": case "ogv": return true;
            default: return false;
        }
    }

    private void selectMedia(Mode mode, Uri uri) {
        if (mode == Mode.IMAGE) {
            read("Готовлю фон…", "Не удалось прочитать картинку. Проверьте файл или выберите другой.",
                    signal -> Wallpaper.prepare(activity, uri, signal), prepared -> {
                        if (prepared.renameTo(Wallpaper.file(activity))) {
                            prefs.setBackground(Wallpaper.IMAGE);
                            refresh.run();
                        } else {
                            prepared.delete();
                            message("Не удалось сохранить картинку.");
                        }
                    }, File::delete);
            return;
        }
        boolean persist = ContentResolver.SCHEME_CONTENT.equals(uri.getScheme());
        read("Проверяю видео…", "Не удалось прочитать видео. Проверьте файл или выберите другой.", signal -> {
            try (AssetFileDescriptor file = activity.getContentResolver().openAssetFileDescriptor(uri, "r", signal)) {
                if (file == null) throw new IOException("Missing file");
                MediaMetadataRetriever media = new MediaMetadataRetriever();
                try {
                    long length = file.getDeclaredLength();
                    if (length == AssetFileDescriptor.UNKNOWN_LENGTH) media.setDataSource(file.getFileDescriptor());
                    else media.setDataSource(file.getFileDescriptor(), file.getStartOffset(), length);
                    String video = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO);
                    String duration = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                    return "yes".equalsIgnoreCase(video) && duration != null && Long.parseLong(duration) > 0;
                } finally {
                    media.release();
                }
            }
        }, valid -> {
            if (!valid) message("В файле не найдена видеодорожка с длительностью.");
            else apply(uri, persist);
        });
    }

    private void readAlbum(Uri uri) {
        read("Открываю папку…", "Папка недоступна. Выберите другую папку.", signal -> {
            String id = DocumentsContract.getTreeDocumentId(uri);
            Uri dir = DocumentsContract.buildDocumentUriUsingTree(uri, id);
            try (Cursor row = activity.getContentResolver().query(dir,
                    new String[]{Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE}, null, null, null, signal)) {
                if (row == null || !row.moveToFirst() || !Document.MIME_TYPE_DIR.equals(row.getString(1))) return null;
                String name = row.getString(0);
                return name == null || name.isEmpty() ? "Выбранная папка" : name;
            }
        }, label -> applyAlbum(uri, label));
    }

    private void applyAlbum(Uri uri, String label) {
        Uri previous = Uri.parse(prefs.albumUri());
        ContentResolver resolver = activity.getContentResolver();
        try {
            if (uri != null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) && !hasReadGrant(resolver, uri)) {
                resolver.takePersistableUriPermission(uri, READ_GRANT);
            }
        } catch (SecurityException | IllegalArgumentException unavailable) {
            message("Не удалось сохранить доступ. Выберите «Папки устройства и USB».");
            return;
        }
        prefs.setAlbum(uri == null ? "" : uri.toString(), label);
        if (!previous.equals(uri) && ContentResolver.SCHEME_CONTENT.equals(previous.getScheme())) {
            releaseGrant(resolver, previous);
        }
        refresh.run();
    }

    private void apply(Uri uri, boolean persist) {
        ContentResolver resolver = activity.getContentResolver();
        Uri previous = Uri.parse(prefs.videoUri());
        boolean addedGrant = false;
        try {
            if (persist && !hasReadGrant(resolver, uri)) {
                resolver.takePersistableUriPermission(uri, READ_GRANT);
                addedGrant = true;
            }
            prefs.setVideo(uri.toString());
        } catch (RuntimeException e) {
            if (addedGrant) releaseGrant(resolver, uri);
            message("Не удалось сохранить доступ к видео. Выберите его через «Папки устройства и USB».");
            return;
        }
        if (!uri.equals(previous) && ContentResolver.SCHEME_CONTENT.equals(previous.getScheme())) {
            releaseGrant(resolver, previous);
        }
        refresh.run();
    }

    private static boolean hasReadGrant(ContentResolver resolver, Uri uri) {
        for (UriPermission grant : resolver.getPersistedUriPermissions()) {
            if (grant.isReadPermission() && uri.equals(grant.getUri())) return true;
        }
        return false;
    }

    private static void releaseGrant(ContentResolver resolver, Uri uri) {
        try {
            resolver.releasePersistableUriPermission(uri, READ_GRANT);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // A removed document or provider may already have revoked the grant.
        }
    }

    private interface Read<T> { T run(CancellationSignal signal) throws Exception; }
    private interface Ready<T> { void show(T result); }

    private <T> void read(String title, String failure, Read<T> read, Ready<T> ready) {
        read(title, failure, read, ready, value -> {});
    }

    private <T> void read(String title, String failure, Read<T> read, Ready<T> ready, Ready<T> discard) {
        CancellationSignal signal = new CancellationSignal();
        AlertDialog wait = new AlertDialog.Builder(activity).setMessage(title)
                .setNegativeButton("Отмена", (d, which) -> signal.cancel())
                .setOnCancelListener(d -> signal.cancel()).show();
        new Thread(() -> {
            T value = null;
            try {
                value = read.run(signal);
            } catch (Exception ignored) {
                // The device may have been unplugged or the file permission revoked.
            }
            final T result = value;
            activity.runOnUiThread(() -> {
                if (signal.isCanceled() || activity.isFinishing() || activity.isDestroyed() || !wait.isShowing()) {
                    if (result != null) discard.show(result);
                    return;
                }
                wait.dismiss();
                if (result == null) message(failure);
                else ready.show(result);
            });
        }, "Luch media picker").start();
    }

    private void message(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }
}
