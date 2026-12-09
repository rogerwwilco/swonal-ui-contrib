# Keep kotlinx.serialization models in shared and wear packages
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.swonal.wear.**$$serializer { *; }
-keepclassmembers class com.swonal.wear.** { *** Companion; }
-keepclasseswithmembers class com.swonal.wear.** { kotlinx.serialization.KSerializer serializer(...); }
