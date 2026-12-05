# @author kongweiguang
# 保留 UniFFI 与 JNA 反射及 JNI 调用符号
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.** { *; }
-keep class uniffi.** { *; }
-keep class com.nndesk.mobile.core.** { *; }
-dontwarn java.awt.**
