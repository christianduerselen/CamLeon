/*
 *  Copyright 2016 The WebRTC project authors. All Rights Reserved.
 *
 *  Use of this source code is governed by a BSD-style license
 *  that can be found in the LICENSE file in the root of the source
 *  tree. An additional intellectual property rights grant can be found
 *  in the file PATENTS.  All contributing project authors may
 *  be found in the AUTHORS file in the root of the source tree.
 */

package org.webrtc;

/*
 * CamLeon: copy of libwebrtc's Camera2Session (stream-webrtc-android 1.3.10) with one change in
 * findCaptureFormat(): libwebrtc's range penalty prefers a low minimum over the requested maximum,
 * so a 60 fps request on e.g. a moto g51 (ranges [10,30] .. [30,30], [60,60]) silently ran at
 * [10,30]. A range whose maximum equals the request now wins, the narrowest among those ([60,60]
 * rather than [15,60], [30,30] rather than [10,30]): a fixed frame rate instead of one that drops in
 * dim light; libwebrtc's choice is the fallback. Used via FpsCamera2Capturer.
 */

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.os.Build;
import android.graphics.Rect;
import android.os.Handler;
import android.util.Range;
import android.view.Surface;
import androidx.annotation.Nullable;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.webrtc.CameraEnumerationAndroid.CaptureFormat;

class FpsCamera2Session implements CameraSession {
  private static final String TAG = "FpsCamera2Session";

  /** Upper bound (fps) of the AE range the most recent session runs with; 0 = none yet. */
  static volatile int activeMaxFps = 0;
  /** CamLeon: zoom (sensor crop before scaling) requested for the running and every future session. */
  static volatile float zoomRatio = 1f;
  @Nullable private static volatile FpsCamera2Session active;

  private static final Histogram camera2StartTimeMsHistogram =
      Histogram.createCounts("WebRTC.Android.Camera2.StartTimeMs", 1, 10000, 50);
  private static final Histogram camera2StopTimeMsHistogram =
      Histogram.createCounts("WebRTC.Android.Camera2.StopTimeMs", 1, 10000, 50);
  private static final Histogram camera2ResolutionHistogram = Histogram.createEnumeration(
      "WebRTC.Android.Camera2.Resolution", CameraEnumerationAndroid.COMMON_RESOLUTIONS.size());

  private static enum SessionState { RUNNING, STOPPED }

  private final Handler cameraThreadHandler;
  private final CreateSessionCallback callback;
  private final Events events;
  private final Context applicationContext;
  private final CameraManager cameraManager;
  private final SurfaceTextureHelper surfaceTextureHelper;
  private final String cameraId;
  private final int width;
  private final int height;
  private final int framerate;

  // Initialized at start
  private CameraCharacteristics cameraCharacteristics;
  private int cameraOrientation;
  private boolean isCameraFrontFacing;
  private int fpsUnitFactor;
  private CaptureFormat captureFormat;

  // Initialized when camera opens
  @Nullable private CameraDevice cameraDevice;
  @Nullable private Surface surface;

  // Initialized when capture session is created
  @Nullable private CameraCaptureSession captureSession;
  @Nullable private CaptureRequest.Builder requestBuilder;

  // State
  private SessionState state = SessionState.RUNNING;
  private boolean firstFrameReported;

  // Used only for stats. Only used on the camera thread.
  private final long constructionTimeNs; // Construction time of this class.

  private class CameraStateCallback extends CameraDevice.StateCallback {
    private String getErrorDescription(int errorCode) {
      switch (errorCode) {
        case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
          return "Camera device has encountered a fatal error.";
        case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
          return "Camera device could not be opened due to a device policy.";
        case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
          return "Camera device is in use already.";
        case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
          return "Camera service has encountered a fatal error.";
        case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
          return "Camera device could not be opened because"
              + " there are too many other open camera devices.";
        default:
          return "Unknown camera error: " + errorCode;
      }
    }

    @Override
    public void onDisconnected(CameraDevice camera) {
      checkIsOnCameraThread();
      final boolean startFailure = (captureSession == null) && (state != SessionState.STOPPED);
      state = SessionState.STOPPED;
      stopInternal();
      if (startFailure) {
        callback.onFailure(FailureType.DISCONNECTED, "Camera disconnected / evicted.");
      } else {
        events.onCameraDisconnected(FpsCamera2Session.this);
      }
    }

    @Override
    public void onError(CameraDevice camera, int errorCode) {
      checkIsOnCameraThread();
      reportError(getErrorDescription(errorCode));
    }

    @Override
    public void onOpened(CameraDevice camera) {
      checkIsOnCameraThread();

      Logging.d(TAG, "Camera opened.");
      cameraDevice = camera;

      surfaceTextureHelper.setTextureSize(captureFormat.width, captureFormat.height);
      surface = new Surface(surfaceTextureHelper.getSurfaceTexture());
      try {
        camera.createCaptureSession(
            Arrays.asList(surface), new CaptureSessionCallback(), cameraThreadHandler);
      } catch (CameraAccessException e) {
        reportError("Failed to create capture session. " + e);
        return;
      }
    }

    @Override
    public void onClosed(CameraDevice camera) {
      checkIsOnCameraThread();

      Logging.d(TAG, "Camera device closed.");
      events.onCameraClosed(FpsCamera2Session.this);
    }
  }

  private class CaptureSessionCallback extends CameraCaptureSession.StateCallback {
    @Override
    public void onConfigureFailed(CameraCaptureSession session) {
      checkIsOnCameraThread();
      session.close();
      reportError("Failed to configure capture session.");
    }

    @Override
    public void onConfigured(CameraCaptureSession session) {
      checkIsOnCameraThread();
      Logging.d(TAG, "Camera capture session configured.");
      captureSession = session;
      try {
        /*
         * The viable options for video capture requests are:
         * TEMPLATE_PREVIEW: High frame rate is given priority over the highest-quality
         *   post-processing.
         * TEMPLATE_RECORD: Stable frame rate is used, and post-processing is set for recording
         *   quality.
         */
        final CaptureRequest.Builder captureRequestBuilder =
            cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        // Set auto exposure fps range.
        captureRequestBuilder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
            new Range<Integer>(captureFormat.framerate.min / fpsUnitFactor,
                captureFormat.framerate.max / fpsUnitFactor));
        captureRequestBuilder.set(
            CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        captureRequestBuilder.set(CaptureRequest.CONTROL_AE_LOCK, false);
        chooseStabilizationMode(captureRequestBuilder);
        chooseFocusMode(captureRequestBuilder);
        applyZoom(captureRequestBuilder);
        applyFocusForZoom(captureRequestBuilder);

        captureRequestBuilder.addTarget(surface);
        requestBuilder = captureRequestBuilder;
        active = FpsCamera2Session.this;
        session.setRepeatingRequest(
            captureRequestBuilder.build(), new CameraCaptureCallback(), cameraThreadHandler);
      } catch (CameraAccessException e) {
        reportError("Failed to start capture request. " + e);
        return;
      }

      surfaceTextureHelper.startListening((VideoFrame frame) -> {
        checkIsOnCameraThread();

        if (state != SessionState.RUNNING) {
          Logging.d(TAG, "Texture frame captured but camera is no longer running.");
          return;
        }

        if (!firstFrameReported) {
          firstFrameReported = true;
          final int startTimeMs =
              (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - constructionTimeNs);
          camera2StartTimeMsHistogram.addSample(startTimeMs);
        }

        // Undo the mirror that the OS "helps" us with.
        // http://developer.android.com/reference/android/hardware/Camera.html#setDisplayOrientation(int)
        // Also, undo camera orientation, we report it as rotation instead.
        final VideoFrame modifiedFrame =
            new VideoFrame(CameraSession.createTextureBufferWithModifiedTransformMatrix(
                               (TextureBufferImpl) frame.getBuffer(),
                               /* mirror= */ isCameraFrontFacing,
                               /* rotation= */ -cameraOrientation),
                /* rotation= */ getFrameOrientation(), frame.getTimestampNs());
        events.onFrameCaptured(FpsCamera2Session.this, modifiedFrame);
        modifiedFrame.release();
      });
      Logging.d(TAG, "Camera device successfully started.");
      if (focusX >= 0f) cameraThreadHandler.post(FpsCamera2Session.this::startPointFocus);
      callback.onDone(FpsCamera2Session.this);
    }

    // Prefers optical stabilization over software stabilization if available. Only enables one of
    // the stabilization modes at a time because having both enabled can cause strange results.
    private void chooseStabilizationMode(CaptureRequest.Builder captureRequestBuilder) {
      final int[] availableOpticalStabilization = cameraCharacteristics.get(
          CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
      if (availableOpticalStabilization != null) {
        for (int mode : availableOpticalStabilization) {
          if (mode == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) {
            captureRequestBuilder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
            captureRequestBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
            Logging.d(TAG, "Using optical stabilization.");
            return;
          }
        }
      }
      // If no optical mode is available, try software.
      final int[] availableVideoStabilization = cameraCharacteristics.get(
          CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
      if (availableVideoStabilization != null) {
        for (int mode : availableVideoStabilization) {
          if (mode == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON) {
            captureRequestBuilder.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
            captureRequestBuilder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
            Logging.d(TAG, "Using video stabilization.");
            return;
          }
        }
      }
      Logging.d(TAG, "Stabilization not available.");
    }

    private void chooseFocusMode(CaptureRequest.Builder captureRequestBuilder) {
      final int[] availableFocusModes =
          cameraCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
      for (int mode : availableFocusModes) {
        if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
          captureRequestBuilder.set(
              CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
          Logging.d(TAG, "Using continuous video auto-focus.");
          return;
        }
      }
      Logging.d(TAG, "Auto-focus is not available.");
    }
  }

  // ---- CamLeon: zoom -------------------------------------------------------------------------

  /** Set the zoom for the running session (re-issues the repeating request) and for future ones. */
  static void setZoom(float ratio) {
    zoomRatio = ratio;
    final FpsCamera2Session s = active;
    if (s != null) s.cameraThreadHandler.post(s::reapplyRequest);
  }

  private void reapplyRequest() {
    checkIsOnCameraThread();
    if (state != SessionState.RUNNING || captureSession == null || requestBuilder == null) return;
    try {
      applyZoom(requestBuilder);
      applyFocusForZoom(requestBuilder);
      captureSession.setRepeatingRequest(
          requestBuilder.build(), new CameraCaptureCallback(), cameraThreadHandler);
    } catch (CameraAccessException | IllegalStateException e) {
      Logging.w(TAG, "zoom: setRepeatingRequest failed: " + e);
    }
  }

  /**
   * Zoom = crop of the sensor image before it is scaled to the capture size, so up to the point where
   * the crop still has more pixels than the output it costs no detail. API 30+ uses CONTROL_ZOOM_RATIO
   * (a logical multi-camera may then also offer ratios below 1 = its wide lens); older devices get
   * the equivalent centred SCALER_CROP_REGION.
   */
  private void applyZoom(CaptureRequest.Builder b) {
    float z = zoomRatio;
    if (Build.VERSION.SDK_INT >= 30) {
      Range<Float> r = cameraCharacteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
      if (r != null) {
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, Math.max(r.getLower(), Math.min(r.getUpper(), z)));
        return;
      }
    }
    Rect arr = cameraCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
    Float max = cameraCharacteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
    if (arr == null) return;
    z = Math.max(1f, Math.min(max == null ? 1f : max, z));
    int w = Math.round(arr.width() / z), h = Math.round(arr.height() / z);
    int x = arr.left + (arr.width() - w) / 2, y = arr.top + (arr.height() - h) / 2;
    b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(x, y, x + w, y + h));
  }

  // ---- CamLeon: focus ------------------------------------------------------------------------

  /** How the running session focuses, for the status ("auto", "fixed 0.58 dpt"); "" before the first start. */
  static volatile String activeFocus = "";
  /** Manual focus in dioptres (1 / metres, 0 = infinity); below 0 = none, the default rule applies. */
  static volatile float manualFocus = -1f;
  /** Lens position of the latest frame in dioptres; below 0 = unknown. */
  static volatile float lensDiopters = -1f;
  /** Nearest focus of the lens in use, in dioptres; 0 = unknown. */
  static volatile float nearestDiopters = 0f;
  private float wideNearest;   // nearest focus of the wide lens, set by wideLensFocus()
  @Nullable private Float wideFocusDiopters;   // null = not looked up yet; 0 = keep auto-focus

  /**
   * Zoom below 1 uses the wide lens of a logical multi-camera. Its continuous auto-focus is not
   * dependable everywhere: a Pixel 9 ultra-wide (which doubles as the macro lens) parked at its 2 cm
   * near limit after the switch from the main lens, reported "focused", and a triggered auto-focus run
   * did not bring it back. A lens that wide is sharp from well under a metre to infinity at one
   * setting, so use that instead: manual focus at half the lens's hyperfocal dioptre value (sharper far
   * away, where the action is). From 1x on the main lens keeps continuous video auto-focus.
   * No usable data for the wide lens (no hyperfocal distance, fixed focus, uncalibrated units) = auto.
   */
  private void applyFocusForZoom(CaptureRequest.Builder b) {
    if (focusX >= 0f && focusPointOnWide != (zoomRatio < 1f) && !"focusing".equals(focusPointState)) {
      // Zoomed onto the other lens: the held distance belongs to the lens that was focused.
      focusX = -1f; focusY = -1f; focusPointState = ""; focusPointDiopters = -1f; focusRun++;
    }
    if (focusX >= 0f) {
      // AF mode AUTO keeps the lens where the last run left it (a new session runs it again).
      b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
      activeFocus = "point";
      return;
    }
    final float wideFixed = wideLensFocus();   // also fills wideNearest
    final Float mainNearest = cameraCharacteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
    nearestDiopters = zoomRatio < 1f && wideNearest > 0f ? wideNearest : (mainNearest == null ? 0f : mainNearest);
    if (manualFocus >= 0f) {
      final float d = nearestDiopters > 0f ? Math.min(manualFocus, nearestDiopters) : manualFocus;
      b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
      b.set(CaptureRequest.LENS_FOCUS_DISTANCE, d);
      activeFocus = String.format(java.util.Locale.ROOT, "manual %.2f dpt", d);
      return;
    }
    final float fixed = zoomRatio < 1f ? wideFixed : 0f;
    if (fixed > 0f) {
      b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
      b.set(CaptureRequest.LENS_FOCUS_DISTANCE, fixed);
      activeFocus = String.format(java.util.Locale.ROOT, "fixed %.2f dpt", fixed);
      return;
    }
    final int[] modes = cameraCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
    if (modes != null) {
      for (int mode : modes) {
        if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
          b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
          activeFocus = "auto";
          return;
        }
      }
    }
    activeFocus = "none";
  }

  /** Focus setting (dioptres) for the widest lens behind this logical camera; 0 = unknown or not usable. */
  private float wideLensFocus() {
    if (wideFocusDiopters != null) return wideFocusDiopters;
    float result = 0f;
    try {
      if (Build.VERSION.SDK_INT >= 28) {
        double widest = 0;
        for (String id : cameraCharacteristics.getPhysicalCameraIds()) {
          final CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
          final float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
          final android.util.SizeF size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
          if (focal == null || focal.length == 0 || size == null) continue;
          final double view = size.getWidth() / focal[0];
          if (view <= widest) continue;
          widest = view;
          final Float hyperfocal = c.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE);
          final Float nearest = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
          final Integer calibration = c.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION);
          final boolean usable = hyperfocal != null && hyperfocal > 0f && nearest != null && nearest > 0f
              && calibration != null
              && calibration != CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED;
          result = usable ? hyperfocal / 2f : 0f;
          wideNearest = usable ? nearest : 0f;
        }
      }
    } catch (CameraAccessException | RuntimeException e) {
      Logging.w(TAG, "wide lens focus lookup failed: " + e);
    }
    Logging.d(TAG, "wide lens focus: " + result + " dpt");
    wideFocusDiopters = result;
    return result;
  }

  // ---- CamLeon: focus point --------------------------------------------------------------------

  /** Point to focus on, in picture coordinates 0..1 (x from the left, y from the top); below 0 = none. */
  static volatile float focusX = -1f;
  static volatile float focusY = -1f;
  /** "" (no point), "focusing", "locked" or "failed" (the last run found no focus; the default rule is back). */
  static volatile String focusPointState = "";
  /** Where a locked point focus ended up, in dioptres (1 / metres); below 0 = unknown. */
  static volatile float focusPointDiopters = -1f;
  private static volatile boolean focusPointOnWide;
  /** Told how a focus-point run ended (on the camera thread). */
  @Nullable static volatile FpsCamera2Capturer.FocusPointListener focusPointListener;
  private int focusRun;

  /**
   * Focus once on a point of the picture and hold that distance (AF mode AUTO moves the lens only on a
   * trigger). Holding matters on a gimbal: after a pan the point shows something else, the distance to
   * the field stays. A zoom change onto the other lens, or a run that finds no focus, returns to the
   * default rule (applyFocusForZoom).
   */
  static void focusAt(float x, float y) {
    focusX = Math.max(0f, Math.min(1f, x));
    focusY = Math.max(0f, Math.min(1f, y));
    focusPointState = "focusing";
    focusPointDiopters = -1f;
    final FpsCamera2Session s = active;
    if (s != null) s.cameraThreadHandler.post(s::startPointFocus);
  }

  /** Manual focus at [diopters] (0 = infinity), or below 0 for the default rule; ends a held focus point. */
  static void setManualFocus(float diopters) {
    manualFocus = diopters;
    focusX = -1f; focusY = -1f; focusPointState = ""; focusPointDiopters = -1f;
    final FpsCamera2Session s = active;
    if (s != null) s.cameraThreadHandler.post(() -> { s.focusRun++; s.reapplyRequest(); });
  }

  /** Drop the focus point: back to manual focus or the default rule. */
  static void focusDefault() {
    focusX = -1f; focusY = -1f; focusPointState = ""; focusPointDiopters = -1f;
    final FpsCamera2Session s = active;
    if (s != null) s.cameraThreadHandler.post(() -> { s.focusRun++; s.reapplyRequest(); });
  }

  private void startPointFocus() {
    checkIsOnCameraThread();
    if (state != SessionState.RUNNING || captureSession == null || requestBuilder == null || focusX < 0f) return;
    final CaptureRequest.Builder b = requestBuilder;
    final int run = ++focusRun;
    focusPointOnWide = zoomRatio < 1f;
    focusPointState = "focusing";
    activeFocus = "point";
    try {
      b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
      final android.hardware.camera2.params.MeteringRectangle region = focusRegion(focusX, focusY);
      if (region != null) {
        b.set(CaptureRequest.CONTROL_AF_REGIONS, new android.hardware.camera2.params.MeteringRectangle[] {region});
      }
      b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);   // release an earlier lock
      captureSession.capture(b.build(), null, cameraThreadHandler);
      b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
      captureSession.setRepeatingRequest(b.build(), new PointFocusCallback(run), cameraThreadHandler);
      b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
      captureSession.capture(b.build(), null, cameraThreadHandler);
      b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
      cameraThreadHandler.postDelayed(() -> finishPointFocus(run, false, -1f), 4000);   // a lens that never answers
    } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
      Logging.w(TAG, "focus point failed: " + e);
      finishPointFocus(run, false, -1f);
    }
  }

  private void finishPointFocus(int run, boolean found, float diopters) {
    checkIsOnCameraThread();
    if (run != focusRun) return;   // already finished, or a newer run / the default rule took over
    focusRun++;
    if (found) {
      focusPointState = "locked";
      focusPointDiopters = diopters;
    } else {
      focusX = -1f; focusY = -1f; focusPointState = "failed"; focusPointDiopters = -1f;
    }
    Logging.d(TAG, "focus point " + focusPointState + " at " + diopters + " dpt");
    if (state != SessionState.RUNNING || captureSession == null || requestBuilder == null) return;
    try {
      if (!found) applyFocusForZoom(requestBuilder);
      captureSession.setRepeatingRequest(
          requestBuilder.build(), new CameraCaptureCallback(), cameraThreadHandler);
    } catch (CameraAccessException | IllegalStateException e) {
      Logging.w(TAG, "focus point: restoring the request failed: " + e);
    }
    final FpsCamera2Capturer.FocusPointListener listener = focusPointListener;
    if (listener != null) listener.onFocusPoint(found, diopters);
  }

  /** The 15 % wide square around a picture point, in the coordinates auto-focus regions use. */
  @Nullable
  private android.hardware.camera2.params.MeteringRectangle focusRegion(float px, float py) {
    final Integer maxRegions = cameraCharacteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
    final Rect array = cameraCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
    if (maxRegions == null || maxRegions < 1 || array == null) return null;
    // Field of view the picture is cut from: with CONTROL_ZOOM_RATIO the whole array stands for the
    // zoomed view, otherwise it is the crop region applyZoom set.
    Rect view = array;
    if (Build.VERSION.SDK_INT < 30
        || cameraCharacteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) == null) {
      final Rect crop = requestBuilder.get(CaptureRequest.SCALER_CROP_REGION);
      if (crop != null) view = crop;
    }
    float x = px, y = py;
    if (getFrameOrientation() == 180) { x = 1f - x; y = 1f - y; }   // phone mounted the other way round
    // The 16:9 picture is the centre of the (usually 4:3) view.
    final float viewAspect = view.width() / (float) view.height();
    final float pictureAspect = captureFormat.width / (float) captureFormat.height;
    if (viewAspect < pictureAspect) y = 0.5f + (y - 0.5f) * (viewAspect / pictureAspect);
    else x = 0.5f + (x - 0.5f) * (pictureAspect / viewAspect);
    final int half = Math.round(view.width() * 0.075f);
    final int cx = view.left + Math.round(x * view.width());
    final int cy = view.top + Math.round(y * view.height());
    final int left = Math.max(view.left, Math.min(view.right - 2 * half, cx - half));
    final int top = Math.max(view.top, Math.min(view.bottom - 2 * half, cy - half));
    return new android.hardware.camera2.params.MeteringRectangle(left, top, 2 * half, 2 * half,
        android.hardware.camera2.params.MeteringRectangle.METERING_WEIGHT_MAX);
  }

  private class PointFocusCallback extends CameraCaptureCallback {
    private final int run;
    private boolean scanning;
    private int frames;
    PointFocusCallback(int run) { this.run = run; }

    @Override
    public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
        android.hardware.camera2.TotalCaptureResult result) {
      super.onCaptureCompleted(session, request, result);
      if (run != focusRun) return;
      frames++;
      final Integer af = result.get(android.hardware.camera2.CaptureResult.CONTROL_AF_STATE);
      if (af == null) return;
      if (af == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) { scanning = true; return; }
      if (!scanning && frames < 20) return;   // a lock still reported from before this run
      if (af == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) {
        final Float d = result.get(android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE);
        finishPointFocus(run, true, d == null ? -1f : d);
      } else if (af == android.hardware.camera2.CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
        finishPointFocus(run, false, -1f);
      }
    }
  }

  private static class CameraCaptureCallback extends CameraCaptureSession.CaptureCallback {
    @Override
    public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
        android.hardware.camera2.TotalCaptureResult result) {
      final Float d = result.get(android.hardware.camera2.CaptureResult.LENS_FOCUS_DISTANCE);
      if (d != null) lensDiopters = d;
    }

    @Override
    public void onCaptureFailed(
        CameraCaptureSession session, CaptureRequest request, CaptureFailure failure) {
      Logging.d(TAG, "Capture failed: " + failure);
    }
  }

  public static void create(CreateSessionCallback callback, Events events,
      Context applicationContext, CameraManager cameraManager,
      SurfaceTextureHelper surfaceTextureHelper, String cameraId, int width, int height,
      int framerate) {
    new FpsCamera2Session(callback, events, applicationContext, cameraManager, surfaceTextureHelper,
        cameraId, width, height, framerate);
  }

  private FpsCamera2Session(CreateSessionCallback callback, Events events, Context applicationContext,
      CameraManager cameraManager, SurfaceTextureHelper surfaceTextureHelper, String cameraId,
      int width, int height, int framerate) {
    Logging.d(TAG, "Create new camera2 session on camera " + cameraId);

    constructionTimeNs = System.nanoTime();

    this.cameraThreadHandler = new Handler();
    this.callback = callback;
    this.events = events;
    this.applicationContext = applicationContext;
    this.cameraManager = cameraManager;
    this.surfaceTextureHelper = surfaceTextureHelper;
    this.cameraId = cameraId;
    this.width = width;
    this.height = height;
    this.framerate = framerate;

    start();
  }

  private void start() {
    checkIsOnCameraThread();
    Logging.d(TAG, "start");

    try {
      cameraCharacteristics = cameraManager.getCameraCharacteristics(cameraId);
    } catch (CameraAccessException | IllegalArgumentException e) {
      reportError("getCameraCharacteristics(): " + e.getMessage());
      return;
    }
    cameraOrientation = cameraCharacteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
    isCameraFrontFacing = cameraCharacteristics.get(CameraCharacteristics.LENS_FACING)
        == CameraMetadata.LENS_FACING_FRONT;

    findCaptureFormat();

    if (captureFormat == null) {
      // findCaptureFormat reports an error already.
      return;
    }

    openCamera();
  }

  private void findCaptureFormat() {
    checkIsOnCameraThread();

    Range<Integer>[] fpsRanges =
        cameraCharacteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
    fpsUnitFactor = Camera2Enumerator.getFpsUnitFactor(fpsRanges);
    List<CaptureFormat.FramerateRange> framerateRanges =
        Camera2Enumerator.convertFramerates(fpsRanges, fpsUnitFactor);
    List<Size> sizes = Camera2Enumerator.getSupportedSizes(cameraCharacteristics);
    Logging.d(TAG, "Available preview sizes: " + sizes);
    Logging.d(TAG, "Available fps ranges: " + framerateRanges);

    if (framerateRanges.isEmpty() || sizes.isEmpty()) {
      reportError("No supported capture formats.");
      return;
    }

    CaptureFormat.FramerateRange bestFpsRange = null;
    for (CaptureFormat.FramerateRange r : framerateRanges) {
      // CamLeon: among the ranges ending at the request take the narrowest ([60,60], [30,30]), so the
      // frame rate asked for is the one delivered: with [15,60] a Pixel 9 ran at 30 fps in dim light,
      // at the same exposure time. A camera that only has wide ranges keeps the one it has.
      if (r.max == framerate * 1000 && (bestFpsRange == null || r.min > bestFpsRange.min)) {
        bestFpsRange = r;
      }
    }
    if (bestFpsRange == null) {
      bestFpsRange =
          CameraEnumerationAndroid.getClosestSupportedFramerateRange(framerateRanges, framerate);
    }
    activeMaxFps = bestFpsRange.max / 1000;

    final Size bestSize = CameraEnumerationAndroid.getClosestSupportedSize(sizes, width, height);
    CameraEnumerationAndroid.reportCameraResolution(camera2ResolutionHistogram, bestSize);

    captureFormat = new CaptureFormat(bestSize.width, bestSize.height, bestFpsRange);
    Logging.d(TAG, "Using capture format: " + captureFormat);
  }

  private void openCamera() {
    checkIsOnCameraThread();

    Logging.d(TAG, "Opening camera " + cameraId);
    events.onCameraOpening();

    try {
      cameraManager.openCamera(cameraId, new CameraStateCallback(), cameraThreadHandler);
    } catch (CameraAccessException | IllegalArgumentException | SecurityException e) {
      reportError("Failed to open camera: " + e);
      return;
    }
  }

  @Override
  public void stop() {
    Logging.d(TAG, "Stop camera2 session on camera " + cameraId);
    checkIsOnCameraThread();
    if (state != SessionState.STOPPED) {
      final long stopStartTime = System.nanoTime();
      state = SessionState.STOPPED;
      stopInternal();
      final int stopTimeMs = (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStartTime);
      camera2StopTimeMsHistogram.addSample(stopTimeMs);
    }
  }

  private void stopInternal() {
    Logging.d(TAG, "Stop internal");
    checkIsOnCameraThread();

    surfaceTextureHelper.stopListening();
    if (active == this) active = null;
    requestBuilder = null;

    if (captureSession != null) {
      captureSession.close();
      captureSession = null;
    }
    if (surface != null) {
      surface.release();
      surface = null;
    }
    if (cameraDevice != null) {
      cameraDevice.close();
      cameraDevice = null;
    }

    Logging.d(TAG, "Stop done");
  }

  private void reportError(String error) {
    checkIsOnCameraThread();
    Logging.e(TAG, "Error: " + error);

    final boolean startFailure = (captureSession == null) && (state != SessionState.STOPPED);
    state = SessionState.STOPPED;
    stopInternal();
    if (startFailure) {
      callback.onFailure(FailureType.ERROR, error);
    } else {
      events.onCameraError(this, error);
    }
  }

  private int getFrameOrientation() {
    int rotation = CameraSession.getDeviceOrientation(applicationContext);
    if (!isCameraFrontFacing) {
      rotation = 360 - rotation;
    }
    return (cameraOrientation + rotation) % 360;
  }

  private void checkIsOnCameraThread() {
    if (Thread.currentThread() != cameraThreadHandler.getLooper().getThread()) {
      throw new IllegalStateException("Wrong thread");
    }
  }
}
