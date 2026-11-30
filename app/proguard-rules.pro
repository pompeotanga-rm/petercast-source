# PeterCast Receiver — regole R8 per la release.
# Nessuna reflection, nessun JNI, nessuna serializzazione JSON su classi proprie (org.json è del framework):
# non servono regole -keep oltre a quelle di default di Android (Activity/Service dal manifest).

# Rimuove i log di debug/verbose dalla release (meno informazioni in logcat, meno codice).
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}

# Stack trace leggibili nei report: conservare il mapping.txt di ogni release.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# AirPlay (JNI): il codice nativo cerca per nome i metodi del listener e le funzioni native.
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
-keep class dev.petercast.receiver.airplay.AirPlayNative { *; }
-keep interface dev.petercast.receiver.airplay.AirPlayNative$Listener { *; }
-keepclassmembers class * implements dev.petercast.receiver.airplay.AirPlayNative$Listener { public *; }
