<p align="center">
  <img src="app/src/main/res/mipmap-xhdpi/ic_launcher.webp" width="96" alt="">
</p>

<h1 align="center">Onizhal</h1>

<p align="center">
  Live camera viewing for Android TV and Google TV<br>
  Developed and maintained by <a href="https://github.com/ElvanParthasarathy">Elvan Parthasarathy</a>
</p>

Watch your cameras together in **Multiview**, press **OK** to see one fullscreen, then use **Left** and **Right** to switch cameras. Onizhal remembers the last camera you watched and focuses it the next time you open the grid.

[Download a release](https://github.com/ElvanParthasarathy/Onizhal/releases) · [Build from source](#build-from-source) · [Report an issue](https://github.com/ElvanParthasarathy/Onizhal/issues)

## Connect your first camera

You’ll need a TV running Android 8.0 or later and a camera that provides a live RTSP stream over TCP. For automatic discovery, connect the TV and camera to the same local network and enable ONVIF on the camera.

1. Open **Settings → Add camera**.
2. Choose **Search the network** and select your camera. If it doesn’t appear, use the manual option and enter its RTSP address.
3. Enter the camera login on the TV. If the camera offers two streams, choose the higher resolution for fullscreen and the lighter stream for Multiview.
4. Save the camera and return to the grid. Repeat for each additional camera.

To change a saved camera, open **Settings → Cameras**.

## Use the remote

| Where | Button | What happens |
|---|---|---|
| Multiview | D-pad | Move between cameras |
| Multiview | OK | Watch the selected camera fullscreen |
| Multiview | Hold OK | Open Settings |
| Fullscreen | Left / Right | Switch to the previous or next camera |
| Fullscreen | Back | Return to Multiview |
| Grid or fullscreen | Menu | Open Settings |
| Settings | Back | Go back one level and return to the selected tile |

## Make it yours

- **Multiview sound** starts off. Turn it on to hear the focused camera. Fullscreen plays audio whenever the stream provides it.
- **App language** lets you follow the TV’s language or choose English or Tamil.
- **Remote shortcut button** lets you assign a spare remote key to open Onizhal. This optional feature uses Android’s accessibility service.

## How Multiview works

Onizhal uses native Android views and a shared EGL surface. On TVs that support several hardware video decoders, it can keep multiple live streams ready as you move through the grid.

On a box with one hardware decoder, the focused camera plays live video. Other tiles refresh from JPEG snapshots. When focus moves, the new camera takes over the decoder. If a camera works fullscreen but its preview stays blank, check whether it exposes a compatible snapshot endpoint.

See the [four-camera test on Tata Play Binge+](https://github.com/ElvanParthasarathy/tataplay-bingeplus-androidtv/blob/main/RAM-REPORT.md#onizhal-multiview) for measurements on Android 11.

## Privacy and troubleshooting

Onizhal stores camera addresses in the app’s private storage. An address can contain a username and password. Remove addresses, credentials and private footage from screenshots and logs before sharing them.

When reporting a playback problem, include your TV model, Android version, camera codec and whether the problem occurs in Multiview, fullscreen or both. Onizhal supports live viewing only. Use the camera’s own software to review SD-card recordings.

## Build from source

Install JDK 17 and Android SDK Platform 37. From the repository root, run this command in Windows PowerShell.

```powershell
.\gradlew.bat --no-daemon -PpublicBuild assembleDirectRelease
```

The direct APK is written to `app/build/outputs/apk/direct/release/app-direct-release.apk`. The public build excludes local ONVIF login defaults. This variant uses development signing, so an in-place update requires the same signing key as the installed app.

**Android package** · `com.elvan.onizhal`

## License

The source is distributed under the [MIT License](LICENSE). The bundled font has its own [SIL Open Font License](fonts/GoogleSansFlex-OFL.txt). The [icon artwork](https://www.thiings.co/things/cctv) and third-party libraries retain their respective licenses.
