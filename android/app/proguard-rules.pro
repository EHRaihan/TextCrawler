# PDFBox loads parts of itself by name (filters, fonts, resources) — keep it intact.
-keep class com.tom_roush.pdfbox.** { *; }
-keep class com.tom_roush.fontbox.** { *; }
-keep class com.tom_roush.harmony.** { *; }
-dontwarn com.gemalto.jp2.**
-dontwarn org.bouncycastle.**
-dontwarn javax.xml.**
-dontwarn java.awt.**

# Jsoup optional integrations
-dontwarn org.jspecify.**
-dontwarn com.google.re2j.**

-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
