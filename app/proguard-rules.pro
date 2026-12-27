# Tolvik R8 keep 规则（1.23.42 起 release 构建启用）
#
# 原则：只为「按名字解析」的二进制契约保留，其余交给 R8。
# 每一条都写清原因，避免以后整段复制导致包体失控。

# ---- kotlinx.serialization ----
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.**
-keepclassmembers class com.mobileagent.** {
    *** Companion;
}
-keepclasseswithmembers class com.mobileagent.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---- 插件二进制契约 ----
# 第三方插件是独立 dex，按类名实现 AgentTool 接口、调用 DefaultImpls 的默认实现。
# 宿主一旦混淆这些名字，所有已安装插件会在 Class.forName 之后 cast 失败。
-keep class com.mobileagent.agent.AgentTool { *; }
-keep class com.mobileagent.agent.AgentTool$DefaultImpls { *; }
-keep interface com.mobileagent.agent.plugin.PluginEntry { *; }
-keep interface com.mobileagent.agent.plugin.PluginTool { *; }
-keep class com.mobileagent.agent.ToolOutputPolicy { *; }
-keep class com.mobileagent.agent.ToolOutputMetadata { *; }
-keep class com.mobileagent.agent.ToolOutputMetadata$* { *; }
-keep class com.mobileagent.model.ToolResult { *; }
-keep class com.mobileagent.model.ToolResult$* { *; }
-keep class com.mobileagent.model.Attachment { *; }

# ---- Rhino ----
# JS 运行时大量使用反射与动态类查找，官方建议整包保留。
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**

# ---- Shizuku ----
# 通过 Binder 与反射访问系统服务，类名与签名必须稳定。
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**

# ---- Room ----
# 实体字段参与列名映射；保留字段名，避免升级校验误报。
-keepclassmembers class com.mobileagent.model.** {
    <fields>;
}
-keep class com.mobileagent.data.db.**_Impl { *; }
-keep class * extends androidx.room.RoomDatabase { *; }

# ---- 其他 ----
# 保留行号，release 崩溃栈才可读。
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
