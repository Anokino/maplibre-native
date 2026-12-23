package org.maplibre.android.maps.renderer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/** Moondo: the deadlines of {@link FramePacer}, with a simulated clock and render thread. */
public class FramePacerTest {

  private static final long MS = 1_000_000L;
  private static final long SECOND = 1_000_000_000L;

  /** A render loop on a simulated clock: render, then wait as the pacer says, waking up {@code oversleep} late. */
  private static final class Loop {
    final FramePacer pacer = new FramePacer();
    long now = 5 * SECOND; // Any origin, as System.nanoTime().
    final List<Long> starts = new ArrayList<>();

    void frame(long renderNanos, long oversleepNanos) {
      starts.add(now);
      pacer.frameStarted(now);
      now += renderNanos;
      long wait = pacer.waitAfterFrame(now);
      if (wait > 0) {
        now += wait + oversleepNanos;
      }
    }

    /** Frames started in [from, from + length). */
    int framesBetween(long from, long length) {
      int count = 0;
      for (long start : starts) {
        if (start >= from && start < from + length) {
          count++;
        }
      }
      return count;
    }

    long shortestInterval(int fromFrame) {
      long shortest = Long.MAX_VALUE;
      for (int i = fromFrame + 1; i < starts.size(); i++) {
        shortest = Math.min(shortest, starts.get(i) - starts.get(i - 1));
      }
      return shortest;
    }
  }

  @Test
  public void unlimitedByDefault() {
    FramePacer pacer = new FramePacer();
    pacer.frameStarted(10 * MS);
    assertEquals(0, pacer.waitAfterFrame(11 * MS));
    pacer.setMaximumFps(0);
    pacer.frameStarted(20 * MS);
    assertEquals(0, pacer.waitAfterFrame(21 * MS));
  }

  @Test
  public void sixtyFramesPerSecondNotSixtyTwo() {
    // The previous code slept (period - render time) rounded down to the millisecond, from the end of each frame:
    // up to 1 ms lost per frame, between 60 and 64 fps for 60 (about 62 on average; 3.4 ms render: 13 + 3.4 =
    // 16.4 ms, 61 fps). Absolute deadlines give 60, whatever the render time and the wake-up jitter.
    Loop loop = new Loop();
    loop.pacer.setMaximumFps(60);
    long start = loop.now;
    while (loop.now < start + 10 * SECOND + 50 * MS) {
      loop.frame(3_400_000L, 80_000L); // 3.4 ms render, woken up 0.08 ms late.
    }
    int frames = loop.framesBetween(start, 10 * SECOND);
    assertTrue("frames in 10 s: " + frames, frames >= 599 && frames <= 601);
    // Each frame starts on its deadline (plus the jitter), not later and later.
    long period = loop.pacer.getPeriodNanos();
    long last = loop.starts.get(600);
    assertTrue(last - start - 600 * period <= 80_000L);
  }

  @Test
  public void neverFasterThanAskedNoCatchUpBurst() {
    Loop loop = new Loop();
    loop.pacer.setMaximumFps(60);
    long period = loop.pacer.getPeriodNanos();
    for (int i = 0; i < 30; i++) {
      loop.frame(4 * MS, 0);
    }
    // Slow frames: 40 ms, then 20 ms (more than a period), then 18 ms (a little more than a period).
    loop.frame(40 * MS, 0);
    loop.frame(20 * MS, 0);
    loop.frame(18 * MS, 0);
    for (int i = 0; i < 60; i++) {
      loop.frame(4 * MS, 50_000L);
    }
    // No two frames less than three quarters of a period apart (no burst to catch up the frames lost).
    assertTrue(loop.shortestInterval(0) >= period - period / 4);
    // And in any one-second window, at most one frame per period.
    for (int i = 0; i < loop.starts.size(); i++) {
      assertTrue(loop.framesBetween(loop.starts.get(i), SECOND) <= 61);
    }
  }

  @Test
  public void smallLatenessIsMadeUp() {
    FramePacer pacer = new FramePacer();
    pacer.setMaximumFps(50); // 20 ms.
    pacer.frameStarted(100 * MS);
    assertEquals(16 * MS, pacer.waitAfterFrame(104 * MS));
    // Woken up 2 ms late (less than a quarter of a period): the next deadline stays at 140 ms.
    pacer.frameStarted(122 * MS);
    assertEquals(14 * MS, pacer.waitAfterFrame(126 * MS));
    // 6 ms late (more than a quarter): deadlines from this frame on.
    pacer.frameStarted(146 * MS);
    assertEquals(16 * MS, pacer.waitAfterFrame(150 * MS));
  }

  @Test
  public void pauseThenRestart() {
    FramePacer pacer = new FramePacer();
    pacer.setMaximumFps(60);
    pacer.frameStarted(SECOND);
    pacer.waitAfterFrame(SECOND + 2 * MS);
    // Nothing to draw for 3 s (WHEN_DIRTY): the next frame starts at once, then one period later.
    long restart = 4 * SECOND;
    pacer.frameStarted(restart);
    assertEquals(restart + pacer.getPeriodNanos() - (restart + 2 * MS), pacer.waitAfterFrame(restart + 2 * MS));
  }

  @Test
  public void waitCutShortDoesNotMoveTheNextDeadlineForward() {
    FramePacer pacer = new FramePacer();
    pacer.setMaximumFps(50); // 20 ms.
    pacer.frameStarted(100 * MS);
    assertEquals(17 * MS, pacer.waitAfterFrame(103 * MS));
    // Interrupted after 5 ms: the frame starts at 108 ms, its slot is still 120 ms -> 140 ms.
    pacer.frameStarted(108 * MS);
    assertEquals(30 * MS, pacer.waitAfterFrame(110 * MS));
  }

  @Test
  public void changeOfRate() {
    FramePacer pacer = new FramePacer();
    pacer.setMaximumFps(60);
    assertEquals(16_666_667L, pacer.getPeriodNanos());
    pacer.frameStarted(SECOND);
    pacer.waitAfterFrame(SECOND + MS);
    pacer.setMaximumFps(30);
    assertEquals(33_333_333L, pacer.getPeriodNanos());
    // Deadlines start again from the next frame.
    pacer.frameStarted(SECOND + 5 * MS);
    assertEquals(33_333_333L - MS, pacer.waitAfterFrame(SECOND + 6 * MS));
  }
}
