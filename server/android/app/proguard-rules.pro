# ProGuard / R8 rules for Synkro Android Server (:app)
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.AnnotationsKt

# kotlinx.serialization
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.synkro.server.**$$serializer { *; }
-keepclassmembers class com.synkro.server.** {
    *** Companion;
}
-keepclasseswithmembers class com.synkro.server.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Shizuku AIDL & binder proxies
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.server.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn moe.shizuku.**

# Ktor CIO & Netty/SLF4J optional bindings
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn org.bouncycastle.**

# Room & Hilt generated classes
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class *
-keep class dagger.hilt.** { *; }
