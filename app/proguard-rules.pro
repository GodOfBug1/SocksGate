# Keep source file and line numbers for readable release stack traces.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Preserve data model classes and fields (library consumer rules for AndroidX,
# Compose, and kotlinx.coroutines are merged automatically by AGP).
-keep class com.socksgate.data.** { *; }
