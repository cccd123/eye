# 当前 release 未开启混淆（isMinifyEnabled = false）。开启前需保留 FastBle 与序列化模型：
-keep class com.clj.fastble.** { *; }
-keepclassmembers class com.museumglasses.guide.data.** { *; }
