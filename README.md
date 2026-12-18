# HDX Comics

A fast comic reader for Fire HDX tablets that are stuck on stock Fire OS.

On Fire OS 4.5.x, Kindle draws each comic page only after you turn to it, so a blank page slides in and the art appears 0.4–2 seconds later. HDX Comics decodes the next two and previous two pages in the background, so the page is already there when you swipe.

It is a normal app. It does not replace the Home screen, touch Kindle, or change any system setting. No root needed.

## Speed

Measured on a Fire HDX 7 (3rd gen, stock Fire OS 4.5.5.3) with automated page turns and screen recording. HDX Comics time is from touch to the page coming to rest:

| | Kindle | HDX Comics |
|---|---|---|
| Black-and-white manga | blank page, art after 0.4–0.8 s | page turn 0.20–0.36 s, no blank frames |
| Color comic | blank page, art after 1.3–2.0 s | page turn 0.20–0.36 s, no blank frames |

## Features

- Lists books in `/sdcard/Books/` and one folder below it, with covers
- Shows each book's own title and author, read from the file, instead of the file name
- Sort by recently read, title or date added. Title order puts volume numbers in order (2 before 10)
- A progress bar and page count on books you have started, and "Finished" on books you have read to the end
- Right-to-left or left-to-right, as set in the book
- Swipe or tap an edge to turn, pinch to zoom
- Remembers where you stopped in each book
- Two-page spreads in landscape on screens 2400 px wide or more (Fire HDX 8.9). Covers and wide pages stay single, and "Shift one page" fixes the pairing per book
- Long-press a book to open it in Kindle instead

## Supported books

DRM-free AZW3 files whose pages are JPEG images. Books bought from the Kindle store are DRM-protected and will not open here; read those in Kindle. PDFs and books HDX Comics cannot read still appear in the list, and tapping them offers to open them in Kindle.

## Install

1. Download `hdxcomics.apk` from Releases.
2. Run `adb install hdxcomics.apk`, or copy the file to the tablet and open it after allowing apps from unknown sources in Settings.
3. Copy your books to the `Books` folder on the tablet.
4. Open **HDX Comics** from the app grid.

To remove it, uninstall it in Settings or run `adb uninstall io.github.ifdoco.hdxcomics`. Your books are not touched.

## Tested on

- Fire HDX 7 (3rd gen), stock Fire OS 4.5.5.3: install, book list, reading, page-turn speed (0.31–0.35 s from touch to rest, no blank frames), open in Kindle, Home screen unchanged
- Fire HDX 7, version 1.1: titles and authors for 69 books checked against the files, title sort, progress after reading
- Android 4.4 emulator at 1600×2560: install, book list, reading, landscape spread, Home screen unchanged

Other devices on Android 4.4 or later have not been tried yet. Reports are welcome.

## Build

Windows, JDK 17, Android SDK Platform 19 and Build Tools 34.0.0. Paths default to `%USERPROFILE%\Tools\android-build\jdk17` and `...\sdk`; override them with `HDXCOMICS_JDK` and `HDXCOMICS_SDK`.

```powershell
$env:HDXCOMICS_KEY_PASSWORD = '<your password>'
.\build.ps1
```

The first build creates `keystore\hdxcomics.p12`. Keep it to sign future updates. The APK is written to `out\hdxcomics.apk`.

## Updates

New releases and other old-hardware work are posted on X: [@IFD_OCO](https://x.com/IFD_OCO). Bug reports and questions go to [Issues](https://github.com/IFD-OCO/hdx-comics/issues).

## Related

- [fire-hdx-thor-runbook](https://github.com/IFD-OCO/fire-hdx-thor-runbook): unlock, TWRP and custom ROMs on the Fire HDX 7 (thor).
- [mjolnir-thor-addon](https://github.com/IFD-OCO/mjolnir-thor-addon): faster boot and screen-off Wi-Fi for Mjölnir 1.0 on thor.

## License

[MIT](LICENSE) covers only the original HDX Comics source code, resources, build script and documentation. It does not cover Android, Fire OS, Kindle, the Android SDK/JDK tools, books or any third-party material.
