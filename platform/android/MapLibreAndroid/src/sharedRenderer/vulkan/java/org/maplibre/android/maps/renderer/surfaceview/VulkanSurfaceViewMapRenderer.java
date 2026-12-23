package org.maplibre.android.maps.renderer.surfaceview;

import android.content.Context;
import androidx.annotation.NonNull;

public class VulkanSurfaceViewMapRenderer extends SurfaceViewMapRenderer {

  public VulkanSurfaceViewMapRenderer(Context context,
                                @NonNull MapLibreVulkanSurfaceView surfaceView,
                                String localIdeographFontFamily) {
    super(context, surfaceView, localIdeographFontFamily);

    this.surfaceView.setRenderer(this);
  }

  @Override
  public void setPresentationSynchronized(boolean enabled) {
    ((MapLibreVulkanSurfaceView) surfaceView).setPresentationSynchronized(enabled);
  }

}
