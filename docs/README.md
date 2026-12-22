**English** | [Magyar](README_HU.md)

<p align="center">
  <img src="images/icon.png" width="128" height="128" alt="QourieR icon">
</p>

<h1 align="center">QourieR</h1>

<p align="center">
  <strong>Move a file from one Android phone to another using nothing but a screen and a camera.</strong>
</p>

### Speed presets

| Preset | QR code | Bytes/code | Codes | Replaced | Ceiling, 60 Hz screen | Ceiling, 120 Hz screen |
| --- | --- | --- | --- | --- | --- | --- |
| Safe | V20-M | 652 | 1 | ≤ 15/s | ~9.5 KB/s | ~9.5 KB/s |
| Balanced | V27-L | 1451 | 2 | ≤ 30/s each | ~85 KB/s | ~85 KB/s |
| Turbo | V40-L | 2939 | 2 | ≤ 60/s each | ~172 KB/s | ~344 KB/s |

Maximum speeds are theoretical maximums. Actual speed also depends on the environment, as well as the cameras and screens of the devices.
File size must be <=32MB.

## Screenshots

<p align="center">
  <img src="images/screenshot_1.png" width="250" alt="Main menu"> &nbsp;&nbsp;&nbsp;&nbsp;
  <img src="images/screenshot_2.png" width="250" alt="Serving a file">
</p>


## Usage

**Sender:** *Serve a file* → browse for the file → pick a speed → *Start broadcasting*. The
screen fills with QR codes; *Show details* adds live stats (refresh rate, codes per second).
You can also share a file into QourieR from any other app.

**Receiver:** *Receive a file* → grant the camera permission → point at the other phone → tap
the codes in the preview to lock focus. The stats under the preview show what the pipeline is
doing: camera resolution and fps, decodes per second and their cost, codes found per frame.
On completion the file is checksum-verified and saved:

- Android 10+ → `Downloads/QourieR/`
- Android 7–9 → the app's own external directory, reachable via the *Share* button

### Getting the best throughput

- Prop both phones up, 10–15 cm apart, so the codes fill most of the camera frame. Hands
  shake; a phone leaning on a mug does not.
- Tap the codes in the receiver's preview to lock focus once the phones are in place.
- Avoid glare on the sender's screen; its brightness is maxed automatically.
- If the codes look small in the preview, or *Codes per frame* stays below the number on
  screen, switch the receiver to **Detail** before dropping the preset.
  
## Supported languages
* English
* Hungarian

Translations are welcome.