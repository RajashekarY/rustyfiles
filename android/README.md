# rustyfiles for Android

A file manager for phones on the same Rust crates as the desktop apps. Experimental.

- `crates/rf-mobile`: the bridge (UniFFI) to `rf-core` and `rf-archive`: listing, sorting, search, copying and moving, the
  trash, archives. Nothing in it is Android's own, so that an iOS app can use it as it is.
- `android/`: the app, in Kotlin with Jetpack Compose. Android 8 and later.

Both stand outside the Windows workspace, as the macOS app does.

What it finds on the start screen (kinds, recent and largest files, what takes the space) comes from one walk through the
storages in `crates/rf-mobile/src/scan.rs`; pictures, video, music and text are shown in the app (`Viewer.kt`).

**Ferry** (`FerryHost.kt`, `FerryScreen.kt`) sends files to rustyfiles on other devices in the same network and takes theirs, by
the desktop's own code (`crates/rf-nearby`) through the Mac app's bridge (`crates/rf-mac/src/ferry.rs`, taken in by path). It is off until
it is turned on, and runs while the app is on the screen or something is on its way. Files are packed on their way where that makes them
smaller: [docs/ferry-compression.md](../docs/ferry-compression.md).

## Building

It needs JDK 17, the Android SDK (platform 36, NDK 28.2.13676358), Python 3 and Rust with the phones' targets:

```
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cd android
./gradlew :app:installDebug -Pabis=arm64-v8a    # one kind of phone; without -Pabis all three
cargo test --manifest-path ../crates/rf-mobile/Cargo.toml --target-dir ../target/mobile
```

Gradle builds the Rust library and generates its Kotlin (`rustCore` in `app/build.gradle.kts`). Icons come from the desktop's
Lucide set: `python3 android/tools/icons.py <name>...`.

## Good to know

- It asks for `MANAGE_EXTERNAL_STORAGE`, which Google Play reviews separately. It has the
  permission for the internet for Ferry alone, which Android asks for also within one's own network.
- Nothing is overwritten: a name that is taken becomes "name (2)".
- Deleted items go to `.rustyfiles-trash` at the top of their storage. Removing the app leaves that folder behind.
- `Android/data` and `Android/obb` are closed to every app by the system.
- Before Android 11, SD cards can be read but not written to.
- The interface is in English only so far.
