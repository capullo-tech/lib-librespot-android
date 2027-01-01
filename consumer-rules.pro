# Targeted keep rules for reflective and JNI call sites in lib-librespot-android

# Decoders.registerDecoder(format, Class) fallback instantiates custom decoders via 3-arg constructor
-keepclassmembers class * extends xyz.gianlu.librespot.player.decoders.Decoder {
    public <init>(xyz.gianlu.librespot.player.decoders.SeekableInputStream, float, int);
}

# JNI native decoder and crypto bridges invoked from liblibrespot_decoders.so
-keep class xyz.gianlu.librespot.audio.decoders.NativeDecoders {
    native <methods>;
}
-keep class xyz.gianlu.librespot.crypto.NativeCrypto {
    native <methods>;
}
-keepclassmembers class xyz.gianlu.librespot.audio.decoders.NativeDecoderBase {
    int jniRead(byte[], int);
    boolean jniSeek(int);
    boolean jniEnsureChunk(int);
    void jniTriggerPrefetch(int);
}

# Keep fields (for RawMessageInfo reflection) on reachable protobuf-javalite messages
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
