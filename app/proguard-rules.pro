# Reglas específicas de Nanotec para builds release.
-dontwarn org.eclipse.jgit.**
-dontwarn java.lang.management.**
-dontwarn javax.management.**
-dontwarn org.slf4j.**
-keep class org.eclipse.jgit.** { *; }
-keepattributes *Annotation*, InnerClasses, Signature
-keep,includedescriptorclasses class com.nanotec.**$$serializer { *; }
-keepclassmembers class com.nanotec.** { *** Companion; }
