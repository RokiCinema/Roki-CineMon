

<table>
  <tr>
    <td width="25%" align="center">
      <img src="app/src/main/res/drawable-nodpi/roki_cinema_s5_logo.png" width="160" alt="Roki-CineMon Logo">
    </td>
    <td width="75%" align="center">
      <img src="screenshots/cinemon-preview.JPG" width="100%" alt="Roki-CineMon Cinematic Preview">
    </td>
  </tr>
</table>

# Roki-CineMon

Roki-CineMon enables direct control of the DC-S5 via USB and displays the camera's LiveView image with various monitoring tools. The app also provides wireless control of the PDMOVIE SMART mini (LiDAR AF) focus motor.

The application combines camera control, cinema monitoring, framing tools and motorized focus control in a single interface.

**Compatibility:** Currently, only the DC-S5 is supported.

Roki-CineMon is an independent third-party project. It is not affiliated with, endorsed by, or developed in cooperation with Panasonic. The application is neither developed nor officially supported by Panasonic.



## License and Credits

Roki-CineMon is released under the MIT License.

The project is based on [lumix-monitor by Boris Patloch](https://github.com/BorisPatloch/lumix-monitor). The original project has been extensively rebuilt, modified and extended for Roki-CineMon. In particular, the original Wi-Fi connection was replaced with a USB/PTP tethering connection.

Additional technical references:

- [libgphoto2](https://github.com/gphoto/libgphoto2) – technical information about the USB/PTP protocol and Panasonic camera communication.
- [pdmotor by Av32000](https://github.com/Av32000/pdmotor) – technical information about the communication protocol of the PDMOVIE SMART mini.

The required license and attribution notices are included in the project.

## Main Sections

1. **CAMERA** – Camera control and LiveView.
2. **CINEMA** – Image and exposure monitoring.
3. **FRAMING** – Framing tools and desqueeze.
4. **PDMOVIE-FOCUS** – Motorized focus control.
5. **SETUP** – Settings and diagnostics.

## Getting Started – Camera Connection

First, open the camera menu and go to **Setup → USB Mode**. Select **PC (Tether)**.

**Important:** Set **USB Power Supply** to **OFF**. This prevents the camera from unnecessarily draining your smartphone's battery.

Then connect the Lumix S5 to your smartphone using a USB-C cable.

When starting the app for the first time, an Android USB permission dialog will appear. Check **"Always use for this USB device"** and tap **OK**.

From then on, Roki-CineMon will automatically open whenever you connect the camera to your smartphone via USB-C.

## CAMERA – Camera Control

Roki-CineMon provides control over the following camera functions:

- USB/PTP connection to the DC-S5.
- LiveView display.
- ISO and aperture control (IRIS).
- Shutter speed control (SHUTTER).
- White balance (WB).
- Picture profile selection and display.
- Exposure mode selection (P / A / S / M).
- Recording quality selection.
- Camera and recording status information.

**Shutter Display (SEC/ISO):**

The **SEC/ISO** mode (Shutter Speed / ISO) is supported, corresponding to the camera's **SS/Gain Operation** setting in the camera menu.

**ANGLE/ISO** (Shutter Angle / ISO) is currently not supported because the shutter angle value cannot be reliably read through the camera interface or the information provided by Lumix Tether.

**Exposure Mode (P / A / S / M):**

Long-pressing the shutter speed field opens a separate selection menu directly below it, allowing you to choose between the four exposure modes P, A, S and M.

**LiveView:**

A single tap on the LiveView image triggers Touch AF when enabled in the SETUP section.
Double-tapping the LiveView image switches between showing and hiding the on-screen controls.
A two-finger gesture (pinch-to-zoom) can be used to zoom in and out of the image.

## CINEMA – Monitoring

The CINEMA section provides various tools for image, color and exposure analysis.

- **LUT:** Enables or disables LUT display in the monitoring view.
- **SCOPE:** Opens the scope window with the available analysis tools.
- **Waveform:** Displays the brightness distribution of the image.
- **RGB Parade:** Displays the red, green and blue color channels separately.
- **Vectorscope:** Visualizes color distribution and saturation.
- **Histogram:** Displays the brightness distribution graphically.
- **PEAKING:** Highlights high-contrast areas to assist with manual focusing.
- **ZEBRAS:** Mark image areas that reach or exceed specific exposure levels.
- **V-FALSECOLOR:** Displays exposure using a false color scale specifically adapted to Panasonic V-Log. The display is based on Panasonic's published V-Log exposure reference values.

The last used scope tool remains selected when reopening the scope window.

Double-tapping the scope window displays the Mini Histogram at the bottom of the screen. Double-tapping the Mini Histogram again returns it to the normal scope window.

## FRAMING – Image Composition

The FRAMING section provides tools for controlling the image composition and displaying different aspect ratios.

- Framing guides and aspect ratio markers.
- Frame guides, including automatic detection.
- Desqueeze functions for anamorphic recordings.
- Image mirroring.

## PDMOVIE-FOCUS

Roki-CineMon enables wireless control of the PDMOVIE SMART mini focus motor via Bluetooth.

**Focus Wheel:**

The vertical Focus Wheel allows manual control of the focus motor via the touchscreen. The current motor position is displayed in the app.

**LIDAR AF:**

Activates LIDAR AF on the PDMOVIE SMART mini motor. As soon as the Focus Wheel is moved manually, LIDAR AF is automatically deactivated.

**A/B Focus Marks:**

Two focus positions can be saved and then accessed directly. The movement speed between the two positions can be adjusted.

**Focus Throw:**

Adjusts the required finger movement to the desired motor travel, allowing individual customization of the Focus Wheel operation.

**Additional Features:**

- Motor calibration.
- Device scanning and Bluetooth connection.
- Adjustable Focus Wheel transparency.

## SETUP – Settings and Diagnostics

**LiveView Quality:**

The quality of the transmitted LiveView image can be adjusted in three levels:

- **LOW** – Lower image quality.
- **STD** – Standard quality and default setting.
- **HIGH** – Higher image quality for more detailed display.

**STD** is selected by default. **HIGH** can be selected for improved image quality.

Reliable use of HIGH depends on the smartphone. This setting has been successfully tested on a Huawei P30. Compatibility may vary on other devices.

**GL Sharpness:**

Since the LiveView image provided by the DC-S5 does not have native Full HD resolution, Roki-CineMon offers additional GL sharpening to improve perceived image sharpness.

This makes it easier to evaluate image details and edges, especially during manual focusing. For the clearest sharpness display, it is recommended to set both GL Sharpness sliders to **100**.

**REC Frame:**

Enables or disables the REC frame display during recording.

**REC Button:**

Enables or disables the REC button in the user interface.

**Language:**

Allows you to select the app language:

- English
- German

**Save:**

Saves the currently selected LiveView resolution setting.

**Touch AF:**

Enables or disables the camera's built-in Touch Autofocus function in the LiveView image. This feature is intended for use with compatible autofocus (AF) lenses and controls the Lumix camera's autofocus directly via USB/PTP.
When enabled, tapping a position in the LiveView image moves the camera's AF area to that position and triggers autofocus.
A short visual frame indicates the selected touch position.
Touch AF does not control the PDMOVIE SMART mini focus motor.

**Diagnostics:**

- USB/PTP communication diagnostics.
- Bluetooth connection diagnostics.
- Display of camera and motor status information.
- Export of diagnostic logs for troubleshooting.

## Building and Development

The project can be opened and compiled using Android Studio.

1. Open the project in Android Studio.
2. Perform Gradle synchronization.
3. Build the debug APK.

Linux/macOS:

```bash
chmod +x gradlew
./gradlew assembleDebug
```

Windows:

```bat
gradlew.bat assembleDebug
```

## Version Information

- **Current Version:** 1.6.138
- **Version Code:** 204
- **Platform:** Android
- **Camera:** DC-S5
- **Focus Motor:** PDMOVIE SMART mini (LiDAR AF)
---

**Roki-CineMon – DC-S5 Camera Control, LiveView Monitoring and PDMOVIE Focus Control.**

