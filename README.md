# NullTrace

**NullTrace** for Android is a local code editor that runs VSCodium directly on your ARM64 Android phone or tablet (Android 10 and newer). Edit projects on your device, manage multiple isolated workspace setups, and use compatible Open VSX extensions without needing a remote server.

---

## Architecture

VSCodium workbench runs completely on your device inside NullTrace with two main parts working together:

```
┌───────────────────────────────────────────────────────────┐
│                    NullTrace Android App                  │
│                                                           │
│  ┌─────────────────────┐      ┌────────────────────────┐  │
│  │  Instance Hub &     │      │  Local VSCodium        │  │
│  │  Full-Screen Editor │◄────►│  Server & Extension    │  │
│  │  (On-Device UI)     │Local │  Host (Background)     │  │
│  └─────────────────────┘      └────────────────────────┘  │
└───────────────────────────────────────────────────────────┘
```

- **Android App & Editor Shell**: Displays the Instance Hub for managing setups and opens each editor in a full-screen view tailored for mobile screens and touch input.
- **Local Background Server**: Starts a private VSCodium server on your device whenever you open an instance, keeping your workspace responsive while you switch between apps.

---

## Who It Is For

- **Developers and students** on ARM64 Android tablets or phones who want a familiar desktop-style code editor on the go—even without an internet connection.
- **Mobile tinkerers and writers** who edit code, scripts, configuration files, or Markdown notes stored on their device or SD card.
- **Users managing separate projects** who want different settings, folders, environment variables, or extensions kept in separate instances.

---

## What Makes It Different

- **Runs locally on your device**: Editing happens on your own phone or tablet rather than streaming from a cloud VM or remote PC.
- **Multi-instance hub**: Create multiple independent VSCodium instances—each with its own name, optional start folder, settings JSON, environment variables, memory limit, and Open VSX extensions—with up to 2 instances running at once.
- **Flexible device and app storage**: Store projects inside private app storage or browse shared internal storage and external SD cards directly.
- **Open VSX extension support**: Install compatible JavaScript, TypeScript, WebAssembly, and Node-based extensions from [Open VSX](https://open-vsx.org) or local `.vsix` files.
- **Mobile-first keyboard tools**: Includes a single-row horizontally scrollable key accessory bar above the touch keyboard with sticky/lockable `Ctrl`, `Alt`, `Shift`, repeating arrows, navigation keys, and shell symbols.

---

## How It Works

1. **Create or configure an instance**: Open NullTrace to view the **Instances** hub. Tap **New instance** (or choose **Configure** from an instance's overflow menu) to set a name and optional start folder (using **Browse** to pick a device or SD card folder), settings JSON, environment variables, Node memory limit, or Open VSX extension IDs.
2. **Allow storage access (optional)**: On Android 11 and newer, NullTrace may prompt for **All files access**. Granting it lets the editor's folder dialog and built-in terminal browse internal shared storage and SD cards directly; if skipped, Android's standard folder picker is used as a fallback.
3. **Open and edit**: Tap any instance row to start its local server and open the VSCodium workbench. You can edit files, open folders (with automatic current-folder tracking on return), install compatible extensions, and run shell commands in the integrated terminal.
4. **Stay, leave, or stop anytime**: Pressing Back or running **Return to Hub** opens a prompt to **Stay**, **Leave** (flushing editor state while keeping the server and terminal session running in the background for up to 3 hours of reconnect grace time), or **Stop instance** (gracefully shutting down the server). Reopening a running or stopped instance restores your last active folder (or updated start folder), layout, and tabs. From the hub overflow menu, tap **Stop** to shut down a running instance or **Delete** to remove app data without deleting your workspace folders.

### Practical Notes

- **Supported devices**: Designed for ARM64 (`arm64-v8a`) devices running Android 10 or higher.
- **Extensions**: Pure JavaScript, TypeScript, WebAssembly, and Node-based extensions work; extensions that ship desktop-only native binaries cannot run on Android.
- **Integrated terminal**: Ships bundled `bash`, BusyBox applets, `git`, `curl`, `ripgrep`, and `openssh` clients alongside Android's fallback shell (`/system/bin/sh`).
- **Storage boundaries**: Android restricts access to `Android/data` and `Android/obb`, and shared device/SD card storage does not support Linux file permissions (`chmod`) or symlinks (use private app storage when you need them).
- **Concurrency**: Up to **2 instances** can run at the same time; stop one running instance before starting a third.

---

## License

NullTrace is licensed under the **MIT License**. See [`LICENSE`](LICENSE) for the full license text.

This application also includes and adapts open-source third-party software (including VSCodium, Visual Studio Code – Code-OSS, VSCodroid adaptations, Node.js, `node-pty`, Termux packages, ripgrep, PCRE2, AndroidX, Apache Commons Compress, and Zstandard JNI). See [`ThirdPartyNotices.txt`](ThirdPartyNotices.txt) for full attributions and license notices.

> Artifact uploads are off until the Actions quota resets (Dec 1). Re-enable after checking Settings > Billing > Usage.

