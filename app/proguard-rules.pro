# Keep the Xposed entry and the hook implementation classes. The module is loaded by
# name from META-INF/xposed/java_init.list, so the entry class must survive shrinking.
-keep class dev.island.iosanim.IslandAnimModule { *; }
-keep class dev.island.iosanim.hooks.** { *; }
-keep class dev.island.iosanim.anim.** { *; }
-dontwarn io.github.libxposed.**
