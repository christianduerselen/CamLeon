package org.webrtc;

import android.content.Context;
import android.hardware.camera2.CameraManager;

/**
 * CamLeon: libwebrtc's Camera2Capturer, but every session is a {@link FpsCamera2Session} so the
 * requested frame rate picks a matching AE range (60 fps really runs at 60 where the camera has it).
 * Lives in org.webrtc because CameraSession and its callbacks are package-private.
 */
public class FpsCamera2Capturer extends Camera2Capturer {
  private final CameraManager cameraManager;

  public FpsCamera2Capturer(Context context, String cameraName, CameraEventsHandler eventsHandler) {
    super(context, cameraName, eventsHandler);
    cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
  }

  /** Zoom (sensor crop) for the running and every future session; see FpsCamera2Session.applyZoom. */
  public static void setZoom(float ratio) {
    FpsCamera2Session.setZoom(ratio);
  }

  /** How the running session focuses ("auto", "fixed 0.58 dpt"); see FpsCamera2Session.applyFocusForZoom. */
  public static String activeFocus() {
    return FpsCamera2Session.activeFocus;
  }

  /** Outcome of a focus-point run: whether focus was found, and the lens position in dioptres (below 0 = unknown). */
  public interface FocusPointListener {
    void onFocusPoint(boolean found, float diopters);
  }

  public static void setFocusPointListener(FocusPointListener listener) {
    FpsCamera2Session.focusPointListener = listener;
  }

  /** Focus once on a picture point (0..1 from the top left) and hold; see FpsCamera2Session.focusAt. */
  public static void focusAt(float x, float y) {
    FpsCamera2Session.focusAt(x, y);
  }

  /** Manual focus in dioptres (0 = infinity), below 0 = the default rule; see FpsCamera2Session.setManualFocus. */
  public static void setManualFocus(float diopters) {
    FpsCamera2Session.setManualFocus(diopters);
  }

  /** {lens position now, nearest focus of the lens in use} in dioptres; below 0 / 0 = unknown. */
  public static float[] lensFocus() {
    return new float[] {FpsCamera2Session.lensDiopters, FpsCamera2Session.nearestDiopters};
  }

  /** Drop the focus point: back to manual focus or the default rule. */
  public static void focusDefault() {
    FpsCamera2Session.focusDefault();
  }

  /** Focus point as {x, y, dioptres}: x below 0 = none, dioptres below 0 = unknown. */
  public static float[] focusPoint() {
    return new float[] {FpsCamera2Session.focusX, FpsCamera2Session.focusY, FpsCamera2Session.focusPointDiopters};
  }

  /** "" (no point), "focusing", "locked" or "failed". */
  public static String focusPointState() {
    return FpsCamera2Session.focusPointState;
  }

  /** Upper bound (fps) of the AE range the camera currently runs with; 0 = not started yet. */
  public static int activeMaxFps() {
    return FpsCamera2Session.activeMaxFps;
  }

  @Override
  protected void createCameraSession(CameraSession.CreateSessionCallback createSessionCallback,
      CameraSession.Events events, Context applicationContext,
      SurfaceTextureHelper surfaceTextureHelper, String cameraName, int width, int height,
      int framerate) {
    FpsCamera2Session.create(createSessionCallback, events, applicationContext, cameraManager,
        surfaceTextureHelper, cameraName, width, height, framerate);
  }
}
