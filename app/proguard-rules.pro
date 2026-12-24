# Xposed 入口类由框架按类名反射实例化
-keep class io.github.luorily.qqtabi.TabiModuleEntry { *; }
-keep class * implements de.robv.android.xposed.IXposedHookLoadPackage { *; }
-keep class * implements de.robv.android.xposed.IXposedHookZygoteInit { *; }
-keep class * extends io.github.libxposed.api.XposedModule { *; }
-keepclasseswithmembernames class * { native <methods>; }
-dontwarn de.robv.android.xposed.**
-dontwarn io.github.libxposed.api.**

# 本包整体保留：QQ 侧通过反射/ActProxy 交互
-keep class io.github.luorily.qqtabi.** { *; }

# 配置文件 JSON 字段名保留
-keepclassmembers class io.github.luorily.qqtabi.config.** {
    <fields>;
    <init>(...);
}
