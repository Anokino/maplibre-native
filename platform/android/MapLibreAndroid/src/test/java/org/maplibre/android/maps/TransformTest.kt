package org.maplibre.android.maps

import android.os.Looper.getMainLooper
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import io.mockk.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.maplibre.android.BaseTest
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
class TransformTest : BaseTest() {

    private lateinit var mapView: MapView
    private lateinit var nativeMapView: NativeMap
    private lateinit var transform: Transform
    private lateinit var cameraChangeDispatcher: CameraChangeDispatcher
    private lateinit var mainLooper: ShadowLooper

    @Before
    fun setup() {
        cameraChangeDispatcher = spyk()
        mapView = mockk()
        nativeMapView = mockk()
        mainLooper = shadowOf(getMainLooper())
        transform = Transform(mapView, nativeMapView, cameraChangeDispatcher)
        every { nativeMapView.isDestroyed } returns false
        every { nativeMapView.cameraPosition } returns CameraPosition.DEFAULT
        every { nativeMapView.cancelTransitions() } answers {}
        every { nativeMapView.jumpTo(any(), any(), any(), any(), any(), any(), any(), any()) } answers {}
        every { nativeMapView.easeTo(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {}
        every { nativeMapView.flyTo(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {}
        every { nativeMapView.minZoom = any() } answers {}
        every { nativeMapView.maxZoom = any() } answers {}
        every { nativeMapView.minPitch = any() } answers {}
        every { nativeMapView.maxPitch = any() } answers {}
    }

    @Test
    fun testMoveCamera() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        val callback = mockk<MapLibreMap.CancelableCallback>()
        every { callback.onFinish() } answers {}

        val target = LatLng(1.0, 2.0)
        val expected = CameraPosition.Builder().target(target).build()
        val update = CameraUpdateFactory.newCameraPosition(expected)

        transform.cameraPosition
        every { nativeMapView.cameraPosition } returns expected
        transform.moveCamera(maplibreMap, update, callback)

        mainLooper.idle()
        verify { cameraChangeDispatcher.onCameraMove() }
        verify { nativeMapView.jumpTo(target, -1.0, -1.0, -1.0, null, -1.0, -1.0, -1.0) }
        verify { callback.onFinish() }
    }

    @Test
    fun testMoveCameraWithRollFovAndCenterAltitude() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        val target = LatLng(1.0, 2.0)
        val expected = CameraPosition.Builder().target(target).roll(5.0).fov(60.0).centerAltitude(120.0).build()
        val update = CameraUpdateFactory.newCameraPosition(expected)

        transform.moveCamera(maplibreMap, update, null)

        mainLooper.idle()
        verify { nativeMapView.jumpTo(target, -1.0, -1.0, -1.0, null, 5.0, 60.0, 120.0) }
    }

    @Test
    fun testEaseAndAnimateCameraWithFov() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }
        every { mapView.addOnCameraDidChangeListener(any()) } answers {}

        val target = LatLng(1.0, 2.0)
        val eased = CameraPosition.Builder().target(target).fov(50.0).build()
        transform.easeCamera(maplibreMap, CameraUpdateFactory.newCameraPosition(eased), 100, false, null)
        verify { nativeMapView.easeTo(target, -1.0, -1.0, -1.0, null, 100, false, -1.0, 50.0, -1.0) }

        val flown = CameraPosition.Builder().target(LatLng(3.0, 4.0)).fov(70.0).build()
        transform.animateCamera(maplibreMap, CameraUpdateFactory.newCameraPosition(flown), 100, null)
        verify { nativeMapView.flyTo(LatLng(3.0, 4.0), -1.0, -1.0, -1.0, null, 100, -1.0, 70.0, -1.0) }
    }

    @Test
    fun testBuilderKeepsRollFovAndCenterAltitude() {
        val built = CameraPosition.Builder().target(LatLng(1.0, 2.0)).roll(5.0).fov(60.0).centerAltitude(120.0).build()
        org.junit.Assert.assertEquals(5.0, built.roll, 0.0)
        org.junit.Assert.assertEquals(60.0, built.fov, 0.0)
        org.junit.Assert.assertEquals(120.0, built.centerAltitude, 0.0)
        val copy = CameraPosition.Builder(built).build()
        org.junit.Assert.assertEquals(built, copy)
    }

    @Test
    fun testMoveCameraToSamePosition() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        val callback = mockk<MapLibreMap.CancelableCallback>()
        every { callback.onFinish() } answers {}

        val expected = CameraPosition.DEFAULT
        val update = CameraUpdateFactory.newCameraPosition(expected)

        transform.moveCamera(maplibreMap, update, null) // Initialize camera position
        transform.moveCamera(maplibreMap, update, callback)

        verify(exactly = 1, verifyBlock = { nativeMapView.jumpTo(any(), any(), any(), any(), any(), any(), any(), any()) })
        verify { callback.onFinish() }
    }

    @Test
    fun testEaseCamera() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        every { mapView.addOnCameraDidChangeListener(any()) } answers { transform.onCameraDidChange(true) }
        every { mapView.removeOnCameraDidChangeListener(any()) } answers {}

        val callback = mockk<MapLibreMap.CancelableCallback>()
        every { callback.onFinish() } answers {}

        val target = LatLng(1.0, 2.0)
        val expected = CameraPosition.Builder().target(target).build()
        val update = CameraUpdateFactory.newCameraPosition(expected)

        transform.easeCamera(maplibreMap, update, 100, false, callback)

        mainLooper.idle()
        verify { nativeMapView.easeTo(target, -1.0, -1.0, -1.0, null, 100, false, -1.0, -1.0, -1.0) }
        verify { callback.onFinish() }
    }

    @Test
    fun testEaseCameraToSamePosition() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        val callback = mockk<MapLibreMap.CancelableCallback>()
        every { callback.onFinish() } answers {}

        val expected = CameraPosition.DEFAULT
        val update = CameraUpdateFactory.newCameraPosition(expected)
        transform.moveCamera(maplibreMap, update, null)

        transform.easeCamera(maplibreMap, update, 100, false, callback)

        verify(exactly = 0, verifyBlock = { nativeMapView.easeTo(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) })
        verify { callback.onFinish() }
    }

    @Test
    fun testAnimateCamera() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        every { mapView.addOnCameraDidChangeListener(any()) } answers { transform.onCameraDidChange(true) }
        every { mapView.removeOnCameraDidChangeListener(any()) } answers {}

        val callback = mockk<MapLibreMap.CancelableCallback>()
        every { callback.onFinish() } answers {}

        val target = LatLng(1.0, 2.0)
        val expected = CameraPosition.Builder().target(target).build()
        val update = CameraUpdateFactory.newCameraPosition(expected)

        transform.animateCamera(maplibreMap, update, 100, callback)

        mainLooper.idle()
        verify { nativeMapView.flyTo(target, -1.0, -1.0, -1.0, null, 100, -1.0, -1.0, -1.0) }
        verify { callback.onFinish() }
    }

    @Test
    fun testAnimateCameraToSamePosition() {
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        val callback = mockk<MapLibreMap.CancelableCallback>()
        every { callback.onFinish() } answers {}

        val expected = CameraPosition.DEFAULT
        val update = CameraUpdateFactory.newCameraPosition(expected)
        transform.moveCamera(maplibreMap, update, null)

        transform.animateCamera(maplibreMap, update, 100, callback)

        verify(exactly = 0, verifyBlock = { nativeMapView.flyTo(any(), any(), any(), any(), any(), any(), any(), any(), any()) })
        verify { callback.onFinish() }
    }

    @Test
    fun testMinZoom() {
        transform.minZoom = 10.0
        verify { nativeMapView.minZoom = 10.0 }
    }

    @Test
    fun testMaxZoom() {
        transform.maxZoom = 10.0
        verify { nativeMapView.maxZoom = 10.0 }
    }

    @Test
    fun testMinPitch() {
        transform.minPitch = 10.0
        verify { nativeMapView.minPitch = 10.0 }
    }

    @Test
    fun testMaxPitch() {
        transform.maxPitch = 10.0
        verify { nativeMapView.maxPitch = 10.0 }
    }

    @Test
    fun testCancelNotInvokedFromOnFinish() {
        val slot = slot<MapView.OnCameraDidChangeListener>()
        every { mapView.addOnCameraDidChangeListener(capture(slot)) } answers { slot.captured.onCameraDidChange(true) }
        every { mapView.removeOnCameraDidChangeListener(any()) } answers {}
        // regression test for https://github.com/mapbox/mapbox-gl-native/issues/13735
        val maplibreMap = mockk<MapLibreMap>()
        every { maplibreMap.cameraPosition } answers { CameraPosition.DEFAULT }

        val target = LatLng(1.0, 2.0)
        val expected = CameraPosition.Builder().target(target).build()

        val callback = object : MapLibreMap.CancelableCallback {
            override fun onCancel() {
                throw IllegalStateException("onCancel shouldn't be called from onFinish")
            }

            override fun onFinish() {
                transform.animateCamera(maplibreMap, CameraUpdateFactory.newCameraPosition(expected), 500, null)
            }
        }
        transform.animateCamera(maplibreMap, CameraUpdateFactory.newCameraPosition(expected), 500, callback)
    }
}
