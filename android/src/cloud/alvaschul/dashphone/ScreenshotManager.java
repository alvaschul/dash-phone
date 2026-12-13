package cloud.alvaschul.dashphone;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Holds the MediaProjection grant. Android gives one consent per boot
 * (and per grant); when it dies the user must tap "Grant screen capture"
 * again — the UI and status say so honestly.
 *
 * Frames are cached (downscaled to max width 1080) as they arrive, because
 * a VirtualDisplay only produces a new frame when the screen changes;
 * acquiring on demand would return null on a static screen.
 */
final class ScreenshotManager {
    private static final ScreenshotManager INSTANCE = new ScreenshotManager();

    static ScreenshotManager get() { return INSTANCE; }

    private MediaProjection projection;
    private ImageReader reader;
    private VirtualDisplay display;
    private HandlerThread thread;
    private volatile Bitmap latest;
    private volatile boolean ready;

    private ScreenshotManager() {}

    boolean isReady() { return ready && latest != null; }
    boolean hasGrant() { return ready; }

    synchronized void init(Context ctx, int resultCode, Intent data) {
        stopLocked();
        MediaProjectionManager mpm =
                (MediaProjectionManager) ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        projection = mpm.getMediaProjection(resultCode, data);
        if (projection == null) throw new IllegalStateException("MediaProjection grant was empty");

        DisplayMetrics dm = new DisplayMetrics();
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        wm.getDefaultDisplay().getRealMetrics(dm);
        int width = dm.widthPixels;
        int height = dm.heightPixels;
        int density = dm.densityDpi;

        thread = new HandlerThread("dashphone-capture");
        thread.start();
        Handler handler = new Handler(thread.getLooper());

        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override public void onImageAvailable(ImageReader r) {
                Image image = null;
                try {
                    image = r.acquireLatestImage();
                    if (image == null) return;
                    Bitmap bmp = imageToBitmap(image);
                    if (bmp != null) {
                        Bitmap scaled = scaleToMaxWidth(bmp, 1080);
                        if (scaled != bmp) bmp.recycle();
                        synchronized (ScreenshotManager.this) {
                            Bitmap old = latest;
                            latest = scaled;
                            if (old != null && old != scaled) old.recycle();
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (image != null) image.close();
                }
            }
        }, handler);

        projection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                synchronized (ScreenshotManager.this) { stopLocked(); }
                LogStore.add("Screen-capture grant ended (re-grant in app)");
                ConnectionManager.get().sendStatus();
                PhoneService.refreshNotification();
            }
        }, handler);

        display = projection.createVirtualDisplay(
                "dashphone", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.getSurface(), null, handler);
        ready = true;
        LogStore.add("Screen capture granted");
    }

    private static Bitmap imageToBitmap(Image image) {
        Image.Plane[] planes = image.getPlanes();
        if (planes.length == 0) return null;
        ByteBuffer buffer = planes[0].getBuffer();
        int pixelStride = planes[0].getPixelStride();
        int rowStride = planes[0].getRowStride();
        int width = image.getWidth();
        int height = image.getHeight();
        int rowPadding = rowStride - pixelStride * width;
        int paddedWidth = width + (pixelStride == 0 ? 0 : rowPadding / pixelStride);
        Bitmap padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888);
        padded.copyPixelsFromBuffer(buffer);
        if (paddedWidth == width) return padded;
        Bitmap cropped = Bitmap.createBitmap(padded, 0, 0, width, height);
        padded.recycle();
        return cropped;
    }

    private static Bitmap scaleToMaxWidth(Bitmap bmp, int maxWidth) {
        if (bmp.getWidth() <= maxWidth) return bmp;
        float ratio = (float) maxWidth / bmp.getWidth();
        int h = Math.max(1, Math.round(bmp.getHeight() * ratio));
        return Bitmap.createScaledBitmap(bmp, maxWidth, h, true);
    }

    /** Base64 JPEG (max width 1080, quality ~70), or null if no grant/frame yet. */
    String captureBase64Jpeg() {
        // Brief wait for the first frame after a fresh grant.
        for (int i = 0; i < 20 && ready && latest == null; i++) {
            try { Thread.sleep(100); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Bitmap bmp = latest;
        if (!ready || bmp == null) return null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        synchronized (this) {
            // latest may be recycled by the frame listener; copy under lock is
            // not enough (listener doesn't take this lock), so compress a copy.
            Bitmap copy;
            try {
                copy = bmp.copy(Bitmap.Config.ARGB_8888, false);
            } catch (Exception e) {
                return null;
            }
            if (copy == null) return null;
            copy.compress(Bitmap.CompressFormat.JPEG, 70, baos);
            copy.recycle();
        }
        return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
    }

    int[] latestSize() {
        Bitmap b = latest;
        return b == null ? null : new int[]{b.getWidth(), b.getHeight()};
    }

    private synchronized void stopLocked() {
        ready = false;
        latest = null;
        if (display != null) { try { display.release(); } catch (Exception ignored) {} display = null; }
        if (reader != null) { try { reader.close(); } catch (Exception ignored) {} reader = null; }
        if (projection != null) { try { projection.stop(); } catch (Exception ignored) {} projection = null; }
        if (thread != null) { try { thread.quitSafely(); } catch (Exception ignored) {} thread = null; }
    }
}
