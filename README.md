# lib-librespot-android

[![](https://jitpack.io/v/capullo-tech/lib-librespot-android.svg)](https://jitpack.io/#capullo-tech/lib-librespot-android)
[![Platform](https://img.shields.io/badge/Platform-Android-green.svg)](https://developer.android.com/guide/)
![Min API](https://img.shields.io/badge/Min%20API-23-green)
![Compile API](https://img.shields.io/badge/Compile%20API-36-green)

An Android port of [librespot-java](https://github.com/librespot-org/librespot-java) packaged as a single Gradle library module. It handles Spotify sessions, Connect playback, and streaming audio with built-in native C/C++ decoders (Vorbis, MP3, FLAC, and AAC).

## Installation

Add JitPack to your `settings.gradle.kts` and include the library:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}

dependencies {
    implementation("com.github.capullo-tech.lib-librespot-android:librespot-android:0.3.0")
}
```

You can also include this repository directly as a git submodule (`include(":lib-librespot-android")`).

## Usage

Create a `Session` and pass it to `Player` along with your `SinkOutput` implementation (for example, backed by Android's `AudioTrack`):

```java
Session.Configuration sessionConfig = new Session.Configuration.Builder()
        .setStoreCredentials(true)
        .setStoredCredentialsFile(new File(getFilesDir(), "credentials.json"))
        .setCacheEnabled(false)
        .build();

Session session = new Session.Builder(sessionConfig)
        .setPreferredLocale(Locale.getDefault().getLanguage())
        .setDeviceType(Connect.DeviceType.SMARTPHONE)
        .setDeviceName("my-app")
        .blob(username, decryptedBlob)
        .create();

PlayerConfiguration playerConfig = new PlayerConfiguration.Builder()
        .setOutputClass(MySinkOutput.class.getName())
        .build();

Player player = new Player(playerConfig, session);
```

See [Jetispot](https://github.com/capullo-tech/Jetispot) for a complete Android integration example.

## License

Based on [librespot-java](https://github.com/librespot-org/librespot-java) (via the [capullo-tech](https://github.com/capullo-tech/librespot-java) fork). Licensed under the [Apache License 2.0](LICENSE).
