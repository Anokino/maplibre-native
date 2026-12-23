package org.maplibre.android.maps.renderer;

/**
 * Moondo: paces the frames of the render thread to a maximum frame rate, on absolute deadlines.
 * <p>
 * Each frame gets a slot of one period; the next frame may start at the end of the slot of the previous one. Deadlines
 * are absolute (previous deadline + period), so the rounding and the wake-up jitter of each wait do not add up into a
 * rate above or below the one asked for. A frame that starts late by more than a quarter of a period moves the
 * deadlines to its own start instead: no burst of catch-up frames, and two frames never start less than three quarters
 * of a period apart, so the rate asked for is never exceeded.
 * <p>
 * Pure logic, without a clock: times are passed in nanoseconds (from {@link System#nanoTime()}). One thread only.
 */
public final class FramePacer {

  private long periodNanos;
  // Start of the slot of the current frame, when there is one (not before the first frame or after a change of rate).
  private long slotStart;
  private boolean hasSlot;

  /** Maximum frame rate; 0 or less removes the limit (the default). */
  public void setMaximumFps(int maximumFps) {
    periodNanos = maximumFps > 0 ? Math.round(1E9 / maximumFps) : 0;
    hasSlot = false;
  }

  public long getPeriodNanos() {
    return periodNanos;
  }

  /** A frame starts at {@code nowNanos}. */
  public void frameStarted(long nowNanos) {
    if (periodNanos == 0) {
      return;
    }
    // Early (a wait cut short): the slot stays, so the next deadline is not moved forward.
    if (!hasSlot || nowNanos - slotStart > periodNanos / 4) {
      // First frame, after a pause or a slow frame: deadlines from now on.
      slotStart = nowNanos;
      hasSlot = true;
    }
  }

  /**
   * The frame that started last is drawn, at {@code nowNanos}: how long to wait before the next frame may start (0 if
   * it may start at once).
   */
  public long waitAfterFrame(long nowNanos) {
    if (periodNanos == 0 || !hasSlot) {
      return 0;
    }
    slotStart += periodNanos;
    return Math.max(0, slotStart - nowNanos);
  }
}
