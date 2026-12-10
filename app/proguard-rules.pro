# Keep BouncyCastle, SQLCipher, Tor, IPtProxy, MapLibre rules
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-keep class net.zetetic.** { *; }
-keep class org.torproject.jni.** { *; }
-keep class net.freehaven.tor.control.** { *; }
-keep class IPtProxy.** { *; }
-keep class go.** { *; }
-keep class org.maplibre.** { *; }
