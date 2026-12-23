package org.maplibre.android.maps.renderer.surfaceview;

import android.content.Context;
import android.util.AttributeSet;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;

import androidx.annotation.UiThread;

import java.lang.ref.WeakReference;

public class MapLibreVulkanSurfaceView extends MapLibreSurfaceView {

  protected final WeakReference<MapLibreVulkanSurfaceView> viewWeakReference = new WeakReference<>(this);

  public MapLibreVulkanSurfaceView(Context context) {
    super(context);
  }

  public MapLibreVulkanSurfaceView(Context context, AttributeSet attrs) {
    super(context, attrs);
  }

  @Override
  protected void createRenderThread() {
    renderThread = new VulkanThread(viewWeakReference);
  }

  // Moondo: synchronized presentation (see MapRenderer#setPresentationSynchronized).

  // Last vsync seen by the UI thread's Choreographer and the display's frame interval, read by the render thread.
  private volatile long lastVsyncNanos;
  private volatile long frameIntervalNanos = 16_666_667L;
  private volatile boolean presentationSynchronized;

  private final Choreographer.FrameCallback vsyncCallback = new Choreographer.FrameCallback() {
    @Override
    public void doFrame(long frameTimeNanos) {
      lastVsyncNanos = frameTimeNanos;
      if (presentationSynchronized) {
        Choreographer.getInstance().postFrameCallback(this);
      }
    }
  };

  /**
   * Presents each map frame at the next vsync of the UI thread after it was drawn, together with the views that the
   * UI thread draws over the map for that frame. UI thread.
   */
  @UiThread
  public void setPresentationSynchronized(boolean enabled) {
    if (presentationSynchronized == enabled) {
      return;
    }
    presentationSynchronized = enabled;
    Choreographer.getInstance().removeFrameCallback(vsyncCallback);
    if (enabled) {
      Display display = getDisplay();
      float refreshRate = display != null ? display.getRefreshRate() : 60f;
      if (refreshRate >= 1f) {
        frameIntervalNanos = (long) (1_000_000_000L / refreshRate);
      }
      lastVsyncNanos = 0;
      Choreographer.getInstance().postFrameCallback(vsyncCallback);
    }
    if (renderThread != null) {
      renderThread.requestRender();
    }
  }

  /** When a frame drawn at {@code drawnAtNanos} is to be presented: just after the following vsync. */
  long presentationTimeFor(long drawnAtNanos) {
    final long period = frameIntervalNanos;
    final long last = lastVsyncNanos;
    // A little after the vsync, so that the frame is not presented before the UI thread's frame starts.
    final long margin = 1_000_000L;
    if (last == 0) {
      // No vsync seen yet: one frame later.
      return drawnAtNanos + period;
    }
    if (last >= drawnAtNanos) {
      // The UI thread's frame already started after this one was drawn: present now.
      return last + margin;
    }
    final long vsyncsSince = (drawnAtNanos - last) / period + 1;
    return last + vsyncsSince * period + margin;
  }

  @Override
  protected void onDetachedFromWindow() {
    presentationSynchronized = false;
    Choreographer.getInstance().removeFrameCallback(vsyncCallback);
    super.onDetachedFromWindow();
  }

  static class VulkanThread extends MapLibreSurfaceView.RenderThread {
    VulkanThread(WeakReference<MapLibreVulkanSurfaceView> surfaceViewWeakRef) {
      super(surfaceViewWeakRef.get().renderThreadManager);
      mSurfaceViewWeakRef = surfaceViewWeakRef;
    }

    @Override
    protected void guardedRun() throws InterruptedException {
      wantRenderNotification = false;

      boolean sizeChanged = false;
      boolean initSurface = false;
      boolean wantRenderNotification = false;
      boolean doRenderNotification = false;
      int w = 0;
      int h = 0;
      Runnable event = null;
      Runnable finishDrawingRunnable = null;
      // Moondo: whether frames are held back for synchronized presentation, and when the frame held is due.
      boolean presentDeferred = false;
      long pendingPresentAt = 0;
      boolean presentNow = false;

      while (true) {
        synchronized (renderThreadManager) {
          while (true) {
            if (shouldExit) {
              return;
            }

            if (!eventQueue.isEmpty()) {
              event = eventQueue.remove(0);
              break;
            }

            // Update the pause state.
            if (paused != requestPaused) {
              paused = requestPaused;
              renderThreadManager.notifyAll();
            }

            // lost surface
            if (!hasSurface && !waitingForSurface) {
              MapLibreVulkanSurfaceView view = mSurfaceViewWeakRef.get();
              if (view != null && graphicsSurfaceCreated) {
                view.renderer.onSurfaceDestroyed();
              }
              // The frame held back, if any, went with the surface.
              pendingPresentAt = 0;
              graphicsSurfaceCreated = false;
              waitingForSurface = true;
              renderThreadManager.notifyAll();
            }

            // acquired surface
            if (hasSurface && waitingForSurface) {
              MapLibreVulkanSurfaceView view = mSurfaceViewWeakRef.get();
              if (view != null) {
                initSurface = true;
                graphicsSurfaceCreated = true;
              }
              waitingForSurface = false;
              renderThreadManager.notifyAll();
            }

            if (doRenderNotification) {
              this.wantRenderNotification = false;
              doRenderNotification = false;
              renderComplete = true;
              renderThreadManager.notifyAll();
            }

            if (this.finishDrawingRunnable != null) {
              finishDrawingRunnable = this.finishDrawingRunnable;
              this.finishDrawingRunnable = null;
            }

            // Moondo: a frame held back is presented when due; the next frame is not drawn before.
            if (pendingPresentAt != 0) {
              long remaining = pendingPresentAt - System.nanoTime();
              if (remaining <= 0 || !graphicsSurfaceCreated || paused) {
                presentNow = true;
                break;
              }
              renderThreadManager.wait(remaining / 1_000_000L, (int) (remaining % 1_000_000L));
              continue;
            }

            // Ready to draw?
            if (readyToDraw() && graphicsSurfaceCreated) {
              if (this.sizeChanged) {
                sizeChanged = true;
                w = width;
                h = height;
                this.wantRenderNotification = true;
                this.sizeChanged = false;
              }
              requestRender = false;
              renderThreadManager.notifyAll();
              if (this.wantRenderNotification) {
                wantRenderNotification = true;
              }
              break;
            } else {
              if (finishDrawingRunnable != null) {
                Log.w(TAG, "Warning, !readyToDraw() but waiting for "
                  + "draw finished! Early reporting draw finished.");
                finishDrawingRunnable.run();
                finishDrawingRunnable = null;
              }
            }
            // By design, this is the only place in a RenderThread thread where we wait().
            renderThreadManager.wait();
          }
        } // end of synchronized(sRenderThreadManager)

        if (event != null) {
          event.run();
          event = null;
          continue;
        }

        if (presentNow) {
          presentNow = false;
          pendingPresentAt = 0;
          MapLibreVulkanSurfaceView view = mSurfaceViewWeakRef.get();
          if (view != null && graphicsSurfaceCreated) {
            view.renderer.presentPending();
          }
          continue;
        }

        if (initSurface) {
          MapLibreVulkanSurfaceView view = mSurfaceViewWeakRef.get();
          if (view != null) {
            view.renderer.onSurfaceCreated(view.getHolder().getSurface());
            initSurface = false;
          }
        }

        if (sizeChanged) {
          MapLibreVulkanSurfaceView view = mSurfaceViewWeakRef.get();
          if (view != null) {
            view.renderer.onSurfaceChanged(w, h);
            sizeChanged = false;
          }
        }

        {
          MapLibreVulkanSurfaceView view = mSurfaceViewWeakRef.get();
          if (view != null) {
            boolean synchronize = view.presentationSynchronized;
            if (synchronize != presentDeferred) {
              // Turning it off presents the frame held, if any.
              view.renderer.setPresentDeferred(synchronize);
              presentDeferred = synchronize;
            }
            // A frame for the compositor (resize, first frame) is shown right away.
            boolean holdThisFrame = presentDeferred && finishDrawingRunnable == null;
            view.renderer.onDrawFrame();
            if (presentDeferred && view.renderer.hasPendingPresent()) {
              if (holdThisFrame) {
                pendingPresentAt = view.presentationTimeFor(System.nanoTime());
              } else {
                view.renderer.presentPending();
              }
            }
            if (finishDrawingRunnable != null) {
              finishDrawingRunnable.run();
              finishDrawingRunnable = null;
            }
          }
        }

        if (wantRenderNotification) {
          doRenderNotification = true;
          wantRenderNotification = false;
        }
      }
    }

    @Override
    public void onWindowResize(int w, int h) {
      synchronized (renderThreadManager) {
        width = w;
        height = h;
        sizeChanged = true;
        requestRender = true;
        renderComplete = false;

        // Don't wait for a frame at the new size, the swapchain is recreated asynchronously
        // and compositor sync is handled by surfaceRedrawNeededAsync
        renderThreadManager.notifyAll();
      }
    }

    @Override
    public boolean ableToDraw() {
      return graphicsSurfaceCreated && readyToDraw();
    }

    private boolean graphicsSurfaceCreated;

    private final WeakReference<MapLibreVulkanSurfaceView> mSurfaceViewWeakRef;
  }
}
