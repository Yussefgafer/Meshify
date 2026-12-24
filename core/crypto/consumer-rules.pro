# Tink 1.24.0 loads no key managers by class-name reflection: HybridConfig
# and SignatureConfig register them through direct static calls, and
# KeysetHandle.getPrimitive resolves PrimitiveConstructor entries by Class
# object. Reachable manager classes therefore survive R8 minification
# (renamed); no keep rule is needed for them.
#
# Two name-based paths do need protection:
#
# 1. The shaded protobuf runtime resolves generated message fields by
#    name (MessageSchema reflectField via Unsafe). The bundled
#    META-INF/proguard/protobuf.pro in tink-android already keeps those
#    fields; keepnames below additionally preserves the generated class
#    names that SerializedForm and the map-default-entry lookup rebuild
#    from Class.getName().
# 2. JsonKeysetWriter writes enum constants with Enum.name() and
#    JsonKeysetReader matches the literal names ("ENABLED", "TINK", ...).
#    Without keeping Tink enum constant names, R8 renames them and the
#    JSON keyset round trip used for peer public keys breaks in release.
-keepnames class * extends com.google.crypto.tink.shaded.protobuf.GeneratedMessageLite

-keepclassmembers enum com.google.crypto.tink.** {
    public static ** *;
}
