# Keep SourceFile + LineNumberTable for mapping.txt stack-trace retrace
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# Serialization runtime needs serializer companion classes, while domain models remain obfuscated
-keepclassmembers class * {
    @kotlinx.serialization.Serializable *;
}
-keepclassmembers class dev.together.p2p.protocol.** {
    static ** serializer();
}
-keepclassmembers class dev.together.p2p.storage.** {
    static ** serializer();
}

# BouncyCastle & Tor / IPtProxy / SQLCipher / MapLibre native/reflection bridges
-dontwarn org.bouncycastle.**
-keep class org.bouncycastle.jce.provider.** { *; }
-keep class net.zetetic.database.** { *; }
-keep class org.torproject.jni.** { *; }
-keep class net.freehaven.tor.control.** { *; }
-keep class IPtProxy.** { *; }
-keep class go.** { *; }
-keep class org.maplibre.** { *; }
