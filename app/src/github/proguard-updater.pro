# Only keep JSON DTO serializer descriptors for GitHub release responses; allow obfuscation of verifier/updater internals
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keepclassmembers class dev.together.p2p.updater.RawReleaseDto** {
    static ** serializer();
}
-keepclassmembers class dev.together.p2p.updater.RawAssetDto** {
    static ** serializer();
}
