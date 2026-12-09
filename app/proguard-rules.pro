# Keep protobuf lite
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.protobuf.**

# Protobuf generated messages (app/src/main/proto) are parsed via GeneratedMessageLite
# and rely on field names like `xxx_` at runtime; R8 obfuscation of these fields breaks parsing.
# Keep all lite message classes by base type so future grpc/proto additions are
# protected regardless of their proto `java_package`.
-keep class ** extends com.google.protobuf.GeneratedMessageLite { *; }
-keep class ** extends com.google.protobuf.GeneratedMessageLite$Builder { *; }

# Keep known generated packages too. This covers generated outer classes and
# grpc descriptors that do not themselves extend GeneratedMessageLite.
-keep class blbl.cat3399.proto.** { *; }
-keep class bilibili.** { *; }
-keep class common.** { *; }
-keep class **Grpc { *; }
-keep class **Grpc$* { *; }

# Keep gRPC OkHttp transport / resolver / load-balancer providers for R8 release builds.
-keep class io.grpc.okhttp.OkHttpChannelProvider { *; }
-keep class io.grpc.internal.DnsNameResolverProvider { *; }
-keep class io.grpc.internal.PickFirstLoadBalancerProvider { *; }
-keep class * extends io.grpc.ManagedChannelProvider { public <init>(); }
-keep class * extends io.grpc.NameResolverProvider { public <init>(); }
-keep class * extends io.grpc.LoadBalancerProvider { public <init>(); }

# Keep IjkPlayer Java API names (JNI depends on stable class/method/field names).
# Without this, release (R8) obfuscation can make `libijkplayer.so` fail to bind and crash on startup.
-keep class tv.danmaku.ijk.** { *; }
-keep class com.debugly.ijkplayer.** { *; }

# ExoPlayerImpl.setVideoEffects() resolves SingleInputVideoGraph$Factory via Class.forName reflection.
-keep class androidx.media3.effect.SingleInputVideoGraph$Factory {
    public <init>(androidx.media3.common.VideoFrameProcessor$Factory);
}
-keep class androidx.media3.effect.DefaultVideoFrameProcessor$Factory { *; }
-keep class androidx.media3.effect.DefaultVideoFrameProcessor$Factory$Builder { *; }
-keep class * implements androidx.media3.effect.GlEffect { *; }
-keep class * extends androidx.media3.effect.BaseGlShaderProgram { *; }
-keep class blbl.cat3399.feature.player.engine.superres.** { *; }
