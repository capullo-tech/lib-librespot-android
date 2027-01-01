# Targeted keep rules for reflective call sites in lib-librespot-android

# Decoders.initDecoder(...) instantiates decoders via 3-arg constructor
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

# JsonMercuryRequest.instantiate(...) instantiates JsonWrapper subclasses via JsonObject constructor
-keepclassmembers class * extends xyz.gianlu.librespot.json.JsonWrapper {
    public <init>(com.google.gson.JsonObject);
}

# SpotifyId.fromUri/fromBase62/fromHex reflectively invoke static factory methods on SpotifyId implementations
-keepclassmembers class * implements xyz.gianlu.librespot.metadata.SpotifyId {
    public static *** from*(java.lang.String);
}

# Keep fields (for RawMessageInfo reflection) and parser() on reachable protobuf-javalite messages
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
    public static com.google.protobuf.Parser parser();
}
