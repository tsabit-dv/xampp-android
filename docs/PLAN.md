# xampp-android — plan and prerequisites

Goal: an APK that runs, on-device, the equivalent of XAMPP: Apache + PHP + MySQL(MariaDB) + phpMyAdmin,
reachable at http://localhost:8080 (Apache) and phpMyAdmin at http://localhost:8080/phpmyadmin.

## Hard constraints on Android (why this is "forced")
1. No official Android builds of httpd / php / mariadb. They must be cross-compiled with the NDK
   (or taken from Termux packages and rebuilt with our own app prefix).
2. W^X (Android 10+, targetSdk >= 29): an app cannot exec() files from its writable data dir.
   Workarounds: (a) targetSdk 28 (what Termux does; blocks Play Store, fine for sideload),
   (b) ship each binary as lib<name>.so in jniLibs/<abi>/ and run it from nativeLibraryDir
   (needs android:extractNativeLibs="true"; works on targetSdk 34+).
3. Non-root: cannot bind ports < 1024 -> Apache on 8080, MariaDB on 3306 (or unix socket).
4. Background kill: run as a foreground service (+ notification, wake lock, battery-optimization exemption).
5. ABI: real phones = arm64-v8a. Local emulators here are x86_64 only (Pixel_Fold_API_35, SIL_Phone) ->
   build both arm64-v8a and x86_64 so we can test on the emulator.
6. Hardcoded prefix: compiled binaries embed paths (/data/data/<pkg>/files/usr/...). Package name must be
   fixed before building the binaries.

## Architecture
- Kotlin app, XML views + viewBinding (same style as other Android projects here).
- Core: ForegroundService "StackService" -> start/stop/status of httpd, mariadbd via ProcessBuilder.
- UI: main screen with Start/Stop per service, status, logs, "open phpMyAdmin" (WebView or external browser).
- First run: extract rootfs (htdocs, phpMyAdmin, php.ini, httpd.conf, my.cnf) from assets -> filesDir,
  run mariadb-install-db, set root password policy.
- Optional later: file manager for htdocs, PHP version info, import/export SQL.

## Binary sourcing (decision needed)
A. Rebuild Termux packages (apache2, php, mariadb, phpmyadmin) with custom prefix via termux-packages
   Docker build image. Fastest path to a working stack. Needs ~30-60 GB free Docker/disk.
B. Own NDK cross-compile of httpd+APR, PHP, MariaDB. Full control, much slower, MariaDB is the hard part.
C. Lighter stack: PHP built-in server (php -S) instead of Apache + MariaDB. Easiest; not true "Apache".

## Prerequisite check (this Mac, 2026-12-11)
- JDK 17 (Homebrew): OK
- ANDROID_HOME set, NDK 27.0.12077973 + 28.2.13676358, CMake, build-tools up to 37, platforms 29..37: OK
- Docker 29.4.3 installed, Docker data currently 9.3 GB: OK, daemon must be running
- Emulators: x86_64 only; NO physical device connected right now (adb devices empty)
- Mac is x86_64 (Intel) -> arm64 builds run under cross toolchain / emulation, slower
- Free disk: ~9.6 GB of 466 GB (98% full)  <-- BLOCKER for option A/B (needs tens of GB)
