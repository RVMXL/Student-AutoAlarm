# Kotlinx Serialization (DTO расписания учебных заведений)
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class ru.uniautoalarm.**$$serializer { *; }
-keepclassmembers class ru.uniautoalarm.** {
    *** Companion;
}
-keepclasseswithmembers class ru.uniautoalarm.** {
    kotlinx.serialization.KSerializer serializer(...);
}
