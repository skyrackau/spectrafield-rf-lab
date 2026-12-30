-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod
-keep class io.spectrafield.research.** { *; }
-keepclassmembers class io.spectrafield.research.** { *; }
-keep,includedescriptorclasses class io.spectrafield.research.**$$serializer { *; }
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
