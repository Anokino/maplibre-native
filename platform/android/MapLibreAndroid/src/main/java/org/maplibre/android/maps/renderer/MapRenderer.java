package org.maplibre.android.maps.renderer;

import android.content.Context;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;

import java.io.File;
import java.util.concurrent.locks.LockSupport;

import androidx.annotation.CallSuper;
import androidx.annotation.Keep;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.UiThread;

import org.maplibre.android.LibraryLoader;
import org.maplibre.android.log.Logger;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapLibreMapOptions;

/**
 * The {@link MapRenderer} encapsulates the render thread.
 * <p>
 * Performs actions on the render thread to manage the resources and
 * render on the one end and acts as a scheduler to request work to
 * be performed on the render thread on the other.
 */
@Keep
public abstract class MapRenderer implements MapRendererScheduler {

  static {
    LibraryLoader.load();
  }

  private static final String TAG = "Mbgl-MapRenderer";

  /**
   * Rendering presentation refresh mode.
   */
  public enum RenderingRefreshMode {
    /**
     * The map is rendered only in response to an event that affects the rendering of the map.
     * This mode is preferred to improve battery life and overall system performance
     */
    WHEN_DIRTY,

    /**
     * The map is repeatedly re-rendered at the refresh rate of the display.
     * This mode is preferred when benchmarking the rendering
     */
    CONTINUOUS,
  }

  // Holds the pointer to the native peer after initialization
  private long nativePtr = 0;
  // Moondo: frame rate limit, asked for on any thread and applied by the render thread on absolute deadlines.
  private volatile int maximumFps = 0;
  private int pacedFps = 0;
  private final FramePacer framePacer = new FramePacer();
  private MapLibreMap.OnFpsChangedListener onFpsChangedListener;

  public static MapRenderer create(MapLibreMapOptions options, @NonNull Context context, Runnable initCallback) {

    MapRenderer renderer = null;
    String localFontFamily = options.getLocalIdeographFontFamily();

    if (options.getTextureMode()) {
      TextureView textureView = new TextureView(context);
      boolean translucentSurface = options.getTranslucentTextureSurface();
      renderer = MapRendererFactory.newTextureViewMapRenderer(context, textureView, localFontFamily,
              translucentSurface, initCallback);
    } else {
      boolean renderSurfaceOnTop = options.getRenderSurfaceOnTop();
      renderer = MapRendererFactory.newSurfaceViewMapRenderer(context, localFontFamily,
              renderSurfaceOnTop, initCallback);
    }

    return renderer;
  }

  public MapRenderer(@NonNull Context context, String localIdeographFontFamily) {
    float pixelRatio = context.getResources().getDisplayMetrics().density;
    initShaderCache(context);

    // Initialize native peer
    nativeInitialize(this, pixelRatio, localIdeographFontFamily);
  }

  public abstract View getView();

  private static boolean shaderCacheInitialized;

  /**
   * Moondo: compiled shaders (and the Vulkan pipeline cache) are kept in the app's cache directory from one launch
   * to the next, unless {@link #setShaderCacheDirectory} was called first.
   */
  private static synchronized void initShaderCache(@NonNull Context context) {
    if (shaderCacheInitialized) {
      return;
    }
    shaderCacheInitialized = true;
    try {
      File dir = new File(context.getCacheDir(), "maplibre-shaders");
      nativeSetShaderCacheDirectory(dir.getAbsolutePath());
    } catch (Throwable error) {
      // Without a cache, shaders are compiled at each launch, as before.
      Logger.e(TAG, "Shader cache unavailable: " + error.getMessage());
    }
  }

  /**
   * Moondo: sets the directory where compiled shaders are kept between launches (created if needed), or disables
   * the cache with null. Call it before the first map is created to replace the default directory
   * ({@code cacheDir/maplibre-shaders}).
   */
  public static synchronized void setShaderCacheDirectory(@Nullable String path) {
    shaderCacheInitialized = true;
    nativeSetShaderCacheDirectory(path);
  }

  /**
   * Moondo: presents each map frame at the vsync after it was drawn instead of right away, so that views drawn
   * over the map by the UI thread for that frame (which reach the screen a vsync later) appear together with it.
   * Only meant while such views move with the map: it adds one vsync of latency to the map. Supported by the
   * Vulkan SurfaceView renderer; does nothing elsewhere.
   *
   * @param enabled true to synchronize the map with the views drawn over it
   */
  public void setPresentationSynchronized(boolean enabled) {
    // Implemented by the renderers that support it.
  }

  public void onStart() {
    // Implement if needed
  }

  public void onPause() {
    // Implement if needed
  }

  public void onResume() {
    // Implement if needed
  }

  public void onStop() {
    // Implement if needed
  }

  public void onDestroy() {
    // Implement if needed
  }

  public abstract void setRenderingRefreshMode(RenderingRefreshMode mode);

  public abstract RenderingRefreshMode getRenderingRefreshMode();

  public void setOnFpsChangedListener(MapLibreMap.OnFpsChangedListener listener) {
    onFpsChangedListener = listener;
  }

  @CallSuper
  protected void onSurfaceCreated(Surface surface) {
    nativeOnSurfaceCreated(surface);
  }

  @CallSuper
  protected void onSurfaceChanged(int width, int height) {
    nativeOnSurfaceChanged(width, height);
  }

  @CallSuper
  protected void onSurfaceDestroyed() {
    nativeOnSurfaceDestroyed();
  }

  @CallSuper
  protected void onDrawFrame() {
    final int fps = maximumFps;
    if (fps != pacedFps) {
      pacedFps = fps;
      framePacer.setMaximumFps(fps);
    }
    framePacer.frameStarted(System.nanoTime());
    try {
      nativeRender();
    } catch (java.lang.Error error) {
      Logger.e(TAG, error.getMessage());
    }
    // Moondo: wait for the next frame's deadline (absolute, below the millisecond: the previous relative sleep,
    // rounded down to the millisecond, gave about 62 fps for 60 and kept the surface's queue full).
    final long wait = framePacer.waitAfterFrame(System.nanoTime());
    if (wait > 0) {
      sleepUntil(System.nanoTime() + wait);
    }
    if (onFpsChangedListener != null) {
      updateFps();
    }
  }

  public void setSwapBehaviorFlush(boolean flush) {
    nativeSetSwapBehaviorFlush(flush);
  }

  /** Moondo: render thread. Holds (or stops holding) the presentation of the frames drawn. */
  public void setPresentDeferred(boolean deferred) {
    nativeSetPresentDeferred(deferred);
  }

  /** Moondo: render thread. Whether a frame drawn is held back, waiting for {@link #presentPending}. */
  public boolean hasPendingPresent() {
    return nativeHasPendingPresent();
  }

  /** Moondo: render thread. Presents the frame held back; false if there was none. */
  public boolean presentPending() {
    return nativePresentPending();
  }

  /**
   * May be called from any thread.
   * <p>
   * Called from the native peer to schedule work on the GL
   * thread. Explicit override for easier to read jni code.
   *
   * @param runnable the runnable to execute
   * @see MapRendererRunnable
   */
  @CallSuper
  void queueEvent(MapRendererRunnable runnable) {
    this.queueEvent((Runnable) runnable);
  }

  /**
   * Moondo: projects points with the camera of the last frame drawn, not the camera of the main
   * thread, which runs ahead while a frame is being drawn. Views laid over the map with these
   * positions stay on it when the renderer falls behind.
   *
   * @param latLngs latitude, longitude pairs
   * @param pixels  receives x, y pairs, in pixels
   * @param camera  receives zoom, pitch in degrees, top and bottom padding in pixels (4 values), or null
   * @return the number of the frame these positions belong to; 0 if no frame was drawn yet
   * (pixels and camera untouched)
   */
  @UiThread
  public long renderedPixelsForLatLngs(@NonNull double[] latLngs, @NonNull double[] pixels,
                                       @Nullable double[] camera) {
    return nativeRenderedPixelsForLatLngs(latLngs, pixels, camera);
  }

  private native long nativeRenderedPixelsForLatLngs(double[] latLngs, double[] pixels, double[] camera);

  private native void nativeInitialize(MapRenderer self,
                                       float pixelRatio,
                                       String localIdeographFontFamily);

  @CallSuper
  @Override
  protected native void finalize() throws Throwable;

  private native void nativeOnSurfaceCreated(Surface surface);

  private native void nativeOnSurfaceChanged(int width, int height);

  private native void nativeOnSurfaceDestroyed();

  protected native void nativeReset();

  private native void nativeRender();

  private native void nativeSetSwapBehaviorFlush(boolean flush);

  private native void nativeSetPresentDeferred(boolean deferred);

  private native boolean nativeHasPendingPresent();

  private native boolean nativePresentPending();

  private static native void nativeSetShaderCacheDirectory(String path);

  private long timeElapsed;

  private void updateFps() {
    long currentTime = System.nanoTime();
    if (timeElapsed > 0) {
      double fps = 1E9 / ((currentTime - timeElapsed));
      onFpsChangedListener.onFpsChanged(fps);
    }
    timeElapsed = currentTime;
  }

  /**
   * The max frame rate at which this render is rendered,
   * but it can't excess the ability of device hardware.
   *
   * @param maximumFps Can be set to arbitrary integer values.
   */
  public void setMaximumFps(int maximumFps) {
    if (maximumFps <= 0) {
      // Not valid, just return
      return;
    }
    this.maximumFps = maximumFps;
  }

  /** Sleeps until {@code deadline} ({@link System#nanoTime()}), or until the thread is interrupted (flag kept). */
  private static void sleepUntil(long deadline) {
    long remaining;
    while ((remaining = deadline - System.nanoTime()) > 0) {
      LockSupport.parkNanos(remaining);
      if (Thread.currentThread().isInterrupted()) {
        return;
      }
    }
  }
}
