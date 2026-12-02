# frpc 通过反射/动态调用不需要保留任何东西；这里是常规保守配置。
-keep class com.frpdock.** { *; }
-keepclassmembers class kotlinx.serialization.json.** { *; }
-dontwarn org.slf4j.**
-dontwarn org.bouncycastle.**
