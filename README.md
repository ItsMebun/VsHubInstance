# VSCodium for Android (Unofficial Android APK)

A personal, silly project that runs the VSCodium code editor locally on your Android phone or tablet as an unofficial Android app (`.apk`), with no laptop or internet connection required.

> **Note:** This is a personal, silly project built just for fun and experimentation.

**Android only:** This release is built exclusively for 64-bit Android devices (Android 10 or newer)—not for Windows, macOS, or Linux desktop computers.

> **Disclaimer:** VSCodium for Android is an independent, unofficial Android port and wrapper. It is not affiliated with, endorsed by, sponsored by, or maintained by the official VSCodium desktop project or Microsoft Corporation.

Whether you are a developer, student, or hobbyist editing code, scripts, or notes on the go, VSCodium for Android brings a familiar desktop-style editing experience to your device—complete with separate workspaces, a built-in terminal, and extension support.

## Key Features

- **Offline and private**: Everything runs locally on your Android phone or tablet instead of streaming from a remote computer or cloud server.
- **Multiple workspaces**: Set up separate instances for different projects—each with its own folder, preferences, and extensions—and keep up to two running at once.
- **Built for touch screens**: Use the scrollable shortcut bar above your keyboard for quick access to `Ctrl`, `Alt`, `Shift`, arrow keys, and common coding symbols, plus smooth text selection in both the editor and terminal.
- **Built-in terminal and tools**: Run commands right inside your workspace with ready-to-use command-line tools including Bash, Git, and Python.
- **Extensions from Open VSX**: Browse, install, and manage compatible themes, language tools, and extensions directly in the app, with automatic compatibility checks and dependency installation.

## Getting Started

1. **Download and install the APK**: Download the latest Android `.apk` file (such as `vscodium-android-v1.0-arm64-release.apk` or `vscodium-android-v1.0-arm64-debug.apk`) from the **Releases** page on a 64-bit Android phone or tablet (Android 10 or newer). Open the `.apk` file and allow installation if prompted. *(This `.apk` will not install or run on Windows, macOS, or Linux PCs.)*
2. **Create a workspace**: Open **VSCodium Android** and tap **New instance**. Give your workspace a name and optionally tap **Browse** to pick a starting folder on your device or SD card.
3. **Allow file access (optional)**: On Android 11 and newer, granting storage access lets you browse shared folders and SD cards directly; otherwise, you can still pick folders using Android's standard file chooser.
4. **Start editing**: Tap your workspace to open the editor. Your active folder and open tabs are saved automatically, and pressing **Back** lets you stay, keep the workspace running in the background, or stop it anytime.

## License & Support

This Android wrapper/port's source code is licensed under the **MIT License** (see [`LICENSE`](LICENSE)). Upstream VSCodium, VS Code – Code-OSS, and bundled third-party components included in built APKs remain under their respective open-source licenses; see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) and [`LICENSES/`](LICENSES/) for full attributions, license texts, and source-code availability details.

Found a bug or have feedback about this Android app? Open an issue on this repository's **Issues** page (not the upstream desktop VSCodium project) with your device model, Android version, and a short description of what happened.
