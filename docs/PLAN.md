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

## Status 2026-12-11
- Decision: option A via GitHub Actions (public repo tsabit-dv/xampp-android), package `com.codeclou.xampp`,
  prefix /data/data/com.codeclou.xampp/files/usr.
- Run #2 (48714517686): apache2, php, mariadb, phpmyadmin built for aarch64 + x86_64 (all green, ~40 min).
  Verified: httpd is ELF aarch64, 0 refs to com.termux, prefix baked in.
- Upload quirk: debs have ':' in names (epoch) -> workflow tars them before upload-artifact.
- Runtime closure (scripts/resolve_closure.py, aarch64): 45 packages, ~505 MB installed
  (mariadb 198, libicu 44, apache2 33, php 82, php-apache 24, phpmyadmin 72). Needs trimming/strip.
- Gap found: mariadb scripts use usr/bin/sh + hostname, sed, find, cat, dirname, uname, chown.
  Not in the closure -> added `base` job (dash coreutils sed findutils inetutils grep) to the workflow.

## Next
1. Re-run workflow with `base`; merge closure + base into one rootfs archive per ABI (strip binaries, drop
   mariadb test/extra tools, drop headers/static libs).
2. Android app (Kotlin, XML views, targetSdk 28): extract rootfs on first run, ForegroundService runs
   httpd (port 8080) and mariadbd (3306/socket), first-run mariadb-install-db, generate httpd.conf/php.ini/my.cnf.
3. Test on x86_64 emulator, then arm64 phone.

## Status 2026-12-11 (later) — app scaffolded and built
- Gradle project at repo root (AGP 8.9.1, Kotlin 2.0.21, Gradle 9.3.1, same combo as cek-imei-hp), module `:app`,
  applicationId com.codeclou.xampp, minSdk 26, targetSdk 28, arm64-v8a only. `./gradlew assembleDebug`
  -> app/build/outputs/apk/debug/app-debug.apk (108 MB, rootfs is a stored asset).
- Working files (debs, rootfs tarball, manifest) live in `work/` (gitignored). To refresh the asset:
  `python3 scripts/build_rootfs.py --abi arm64-v8a --termux-arch aarch64 --debs work/debs --out work/rootfs-arm64-v8a.tar.gz`
  then copy it to app/src/main/assets/rootfs-arm64-v8a.bin (NOT .gz: asset merging gunzips *.gz files, which broke the first build).
- Code: Paths (baked prefix constants), RootfsInstaller + TarExtractor (own tar reader), ConfigWriter
  (httpd.conf with prefork + libphp, php.ini, my.cnf, phpMyAdmin config), Stack (daemon supervisor),
  StackService (foreground + wake lock), MainActivity.
- Verified on the JVM: TarExtractorTest extracts the real rootfs and matches all 7445 manifest entries.
- NOT verified on a device: httpd/mariadbd/php actually starting, mariadb-install-db, phpMyAdmin login.
- Apache listens on 127.0.0.1:8080 only; root has an empty password (XAMPP default).

## Error reports (2026-12-11)
- `ErrorLogger` writes `xampp-log-<yyyyMMdd-HHmmss>.txt` to the public Download folder (MediaStore on Android 10+,
  direct write + WRITE_EXTERNAL_STORAGE on Android 8/9) and a copy to files/logs.
- Triggered by: start failures, a daemon exiting unexpectedly (watcher thread), uncaught exceptions (XamppApp),
  and the "Save log to Download" button. Report = device info, runtime file checks, `httpd -v/-t`,
  `mariadbd --version`, `php -v`, tails of all logs, httpd.conf and my.cnf.

## Findings on the Infinix NOTE 50 Pro (Android 16, XOS), 2026-12-11
- Everything runs on-device: Apache 2.4.72, PHP 8.5.13, MariaDB 13.1.2, phpMyAdmin (login root / empty password).
- Phantom process killer: `dumpsys activity settings` shows `max_phantom_processes=8` (AOSP default 32).
  system_server logged `am_kill ... httpd/mariadbd "Trimming phantom processes"` when the app returned to the
  foreground. Fix in app: Apache capped at 1 parent + 5 workers (+1 mariadbd = 7). Verified: 3 background/foreground
  cycles + 60 parallel requests, no am_kill.
- App freeze: when the app is in the background the whole process (and Apache/MariaDB) is frozen by the XOS power
  manager. A request to :8080 times out in the background and returns 200 in the foreground; the in-app monitor logs
  `monitor gap Ns`. Not the AOSP cached-apps freezer (app is not on the deviceidle whitelist, bucket 5).
  Open: whitelist the app (deviceidle / XOS Phone Master) and re-test with the background-request test.
- Debug build is debuggable: `adb shell run-as com.codeclou.xampp cat files/logs/app.log` reads the event log.
- Process.destroy() is SIGKILL on Android; daemons are stopped with SIGTERM via their pid files.

## In-app browser (v0.2.0, 2026-12-11)
- Hiber (Transsion) freezes the whole app uid in the background; whitelisting in deviceidle did not help. The app now
  ships `WebActivity` (WebView) so phpMyAdmin is used with the app in the foreground (FLAG_KEEP_SCREEN_ON).
  Needs `usesCleartextTraffic` because targetSdk 28 blocks plain http by default.
- Verified on the Infinix: login root/empty, dashboard (MariaDB 13.1.2 via UNIX socket), SQL tab,
  `CREATE DATABASE` executed from the SQL tab and seen by an independent mariadb client.
- Known limits: phpMyAdmin export is a POST download (DownloadManager cannot replay it); import via file chooser is
  supported but untested; servers still freeze when the user leaves the app.
