# kotlinx.serialization：保留生成的序列化器（官方规则已随库发布，这里补充导航路由对象）
-keepclassmembers @kotlinx.serialization.Serializable class com.hearth.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.hearth.**$$serializer { *; }
# 导航路由和其他 @Serializable 的 object：运行时按类型找序列化器要靠 INSTANCE 字段。不 keep 的话 R8 会把
# 只在 composable<X> 里用到的路由对象并进别的类，INSTANCE 和 serializer() 都没了（2.0.0 正式包：
# TasksDestination 被并进 Hilt 的 LazyMapKey 类，一打开就闪退「Serializer for class 'L4' is not found」）。
-keep,allowobfuscation @kotlinx.serialization.Serializable class com.hearth.** {
    public static ** INSTANCE;
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}

# Retrofit 接口方法依赖泛型签名
-keepattributes Signature, InnerClasses, EnclosingMethod, *Annotation*
-keep,allowobfuscation,allowshrinking interface retrofit2.Call
-keep,allowobfuscation,allowshrinking class kotlin.coroutines.Continuation

# OkHttp 的可选依赖
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
