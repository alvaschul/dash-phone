package cloud.alvaschul.dashphone;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;

import org.json.JSONObject;

import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * push_file (v1.1): save one image/video pushed by Dash into the phone
 * gallery via MediaStore (Pictures/DashPhone), so gallery / Facebook photo
 * pickers see it. Validated here as well as on the relay: basename only,
 * image/video extensions only, mime must match the extension, <= 25 MiB.
 * No storage permission needed on Android 10+ for inserting own media.
 */
final class FilePush {
    private static final long MAX_BYTES = 25L * 1024 * 1024;
    private static final Pattern NAME_RE = Pattern.compile(
            "^[A-Za-z0-9][A-Za-z0-9._ \\-]{0,100}\\.(?:jpg|jpeg|png|webp|gif|mp4|mov|webm)$",
            Pattern.CASE_INSENSITIVE);
    private static final Map<String, String> MIME_BY_EXT = new HashMap<String, String>();
    static {
        MIME_BY_EXT.put("jpg", "image/jpeg");
        MIME_BY_EXT.put("jpeg", "image/jpeg");
        MIME_BY_EXT.put("png", "image/png");
        MIME_BY_EXT.put("webp", "image/webp");
        MIME_BY_EXT.put("gif", "image/gif");
        MIME_BY_EXT.put("mp4", "video/mp4");
        MIME_BY_EXT.put("mov", "video/quicktime");
        MIME_BY_EXT.put("webm", "video/webm");
    }

    private FilePush() {}

    static JSONObject save(Context app, JSONObject args) throws Exception {
        String filename = args.optString("filename", "");
        if (!NAME_RE.matcher(filename).matches() || filename.contains("..")
                || !filename.equals(filename.trim())) {
            throw new Exception("invalid filename: " + filename);
        }
        String ext = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase();
        String mime = MIME_BY_EXT.get(ext);
        String givenMime = args.optString("mime_type", "");
        if (!givenMime.isEmpty() && !givenMime.equals(mime)) {
            throw new Exception("mime_type " + givenMime + " not allowed for ." + ext);
        }
        String b64 = args.optString("data_base64", "");
        if (b64.isEmpty()) throw new Exception("data_base64 required");
        // Reject oversize before decoding (base64 expands 3 bytes -> 4 chars).
        if (b64.length() > ((MAX_BYTES + 2) / 3) * 4 + 4) {
            throw new Exception("file too large (max " + MAX_BYTES + " bytes)");
        }
        byte[] data;
        try {
            data = Base64.decode(b64, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new Exception("data_base64 is not valid base64");
        }
        if (data.length == 0) throw new Exception("file is empty");
        if (data.length > MAX_BYTES) {
            throw new Exception("file too large: " + data.length
                    + " bytes (max " + MAX_BYTES + ")");
        }
        long declared = args.optLong("size", -1);
        if (declared >= 0 && declared != data.length) {
            throw new Exception("size mismatch: declared " + declared
                    + ", decoded " + data.length);
        }
        if (Build.VERSION.SDK_INT < 29) {
            throw new Exception("push_file requires Android 10+ (MediaStore)");
        }

        boolean video = mime.startsWith("video/");
        Uri collection = video
                ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/DashPhone");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        ContentResolver resolver = app.getContentResolver();
        Uri uri = resolver.insert(collection, values);
        if (uri == null) throw new Exception("MediaStore insert failed");
        try {
            OutputStream out = resolver.openOutputStream(uri);
            if (out == null) throw new Exception("could not open MediaStore output");
            try {
                out.write(data);
                out.flush();
            } finally {
                out.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
        } catch (Exception e) {
            try { resolver.delete(uri, null, null); } catch (Exception ignored) {}
            throw e;
        }

        // MediaStore may rename on collision (e.g. "name (1).jpg"); report
        // the real saved name.
        String savedName = filename;
        Cursor c = null;
        try {
            c = resolver.query(uri,
                    new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) savedName = n;
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }

        LogStore.add("push_file saved " + savedName + " (" + data.length + " bytes)");
        JSONObject out = new JSONObject();
        out.put("name", savedName);
        out.put("uri", uri.toString());
        out.put("size", data.length);
        out.put("mime_type", mime);
        out.put("relative_path", "Pictures/DashPhone");
        return out;
    }
}
