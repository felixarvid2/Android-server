# Ktor och coroutines refererar till JVM-klasser som inte finns på Android.
-dontwarn java.lang.management.**
-dontwarn org.slf4j.impl.**
-dontwarn io.ktor.util.debug.**
-dontwarn com.typesafe.config.**
-keep class org.slf4j.nop.** { *; }
