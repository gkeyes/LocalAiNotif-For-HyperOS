package io.github.internetbugs.localainotif;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Minimal non-exported, read-only ContentProvider that shares exported log files
 * from {@code cache/exported_logs/} via temporary URI permissions without AndroidX FileProvider.
 */
public final class LogShareProvider extends ContentProvider {
    static final String EXPORT_DIR_NAME = "exported_logs";
    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9._-]+\\.txt$");
    private static final String[] DEFAULT_PROJECTION = {
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE
    };

    static File exportDirectory(Context context) {
        return new File(context.getCacheDir(), EXPORT_DIR_NAME);
    }

    static Uri getUriForFile(File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(Config.LOG_PROVIDER_AUTHORITY)
                .appendPath(file.getName())
                .build();
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        try {
            return resolveFile(uri) != null ? "text/plain" : null;
        } catch (FileNotFoundException | SecurityException ignored) {
            return null;
        }
    }

    @Override
    public Cursor query(
            Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = resolveFile(uri);
        } catch (FileNotFoundException | SecurityException ignored) {
            return null;
        }
        String[] cols = (projection != null && projection.length > 0) ? projection : DEFAULT_PROJECTION;
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) {
                row[i] = file.getName();
            } else if (OpenableColumns.SIZE.equals(cols[i])) {
                row[i] = file.length();
            }
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new SecurityException("Read-only log provider rejects mode: " + mode);
        }
        File file = resolveFile(uri);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private File resolveFile(Uri uri) throws FileNotFoundException {
        Context context = getContext();
        if (context == null || uri == null || !Config.LOG_PROVIDER_AUTHORITY.equals(uri.getAuthority())) {
            throw new FileNotFoundException("Invalid log URI");
        }
        java.util.List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() != 1) {
            throw new FileNotFoundException("Invalid log path");
        }
        String name = segments.get(0);
        if (name == null || !SAFE_NAME.matcher(name).matches()) {
            throw new SecurityException("Unsafe log file name");
        }
        try {
            File baseDir = exportDirectory(context).getCanonicalFile();
            File target = new File(baseDir, name).getCanonicalFile();
            String prefix = baseDir.getPath() + File.separator;
            if (!target.getPath().startsWith(prefix)) {
                throw new SecurityException("Log file escapes export directory");
            }
            if (!target.isFile()) {
                throw new FileNotFoundException("Exported log file not found");
            }
            return target;
        } catch (IOException e) {
            FileNotFoundException fnf = new FileNotFoundException("Cannot resolve log file");
            fnf.initCause(e);
            throw fnf;
        }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("Read-only log provider");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only log provider");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("Read-only log provider");
    }
}
