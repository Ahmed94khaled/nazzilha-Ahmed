package com.ahmed.flow;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;

// Serves only files the app itself created, by simple name:
//   content://com.ahmed.flow.files/apk/<name.apk>     -> files/updates/
//   content://com.ahmed.flow.files/shared/<name>      -> cache/shared/
// (No encoded absolute paths in URIs: the package installer and some OEM
//  ROMs mangle %2F, which broke in-app update installs.)
public class ApkProvider extends ContentProvider {
    private File resolve(Uri uri) throws FileNotFoundException {
        String kind = uri.getPathSegments().size() > 0 ? uri.getPathSegments().get(0) : "";
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains(".."))
            throw new FileNotFoundException("bad name");
        File dir;
        if ("apk".equals(kind)) dir = new File(getContext().getFilesDir(), "updates");
        else if ("shared".equals(kind)) dir = new File(getContext().getCacheDir(), "shared");
        else throw new FileNotFoundException("bad kind");
        File f = new File(dir, name);
        try {
            if (!f.getCanonicalPath().startsWith(dir.getCanonicalPath()))
                throw new FileNotFoundException("outside");
        } catch (java.io.IOException e) { throw new FileNotFoundException("io"); }
        if (!f.exists()) throw new FileNotFoundException(name);
        return f;
    }
    @Override public boolean onCreate() { return true; }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public String getType(Uri uri) {
        String n = String.valueOf(uri.getLastPathSegment()).toLowerCase();
        if (n.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".xls")) return "application/vnd.ms-excel";
        if (n.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (n.endsWith(".csv")) return "text/csv";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mp3")) return "audio/mpeg";
        if (n.endsWith(".m4a")) return "audio/mp4";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".ogg")) return "audio/ogg";
        return "application/octet-stream";
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
        // The package installer asks for display name/size before installing.
        try {
            File f = resolve(u);
            MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
            c.addRow(new Object[]{f.getName(), f.length()});
            return c;
        } catch (Exception e) { return null; }
    }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
