# Dubaovi — regras do ProGuard (build release)
# Mantém classes do app e do ExoPlayer/OkHttp.
-keep class com.dubaovi.app.** { *; }
-dontwarn org.json.**
