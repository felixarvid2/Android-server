# Ktor och coroutines refererar till JVM-klasser som inte finns på Android.
-dontwarn java.lang.management.**
-dontwarn org.slf4j.impl.**
-dontwarn io.ktor.util.debug.**
-dontwarn com.typesafe.config.**
-keep class org.slf4j.nop.** { *; }

# JSch hittar sina algoritmer genom klassnamn i text, och flera av dem syns bara inom paketet.
# Därför måste allt ligga kvar där det är. Annars fungerar ingen SSH-tunnel i den krympta appen.
-keep,allowshrinking class com.jcraft.jsch.** { *; }
-keep class com.jcraft.jsch.jce.** { *; }
-keep class com.jcraft.jsch.bc.XDH { *; }
-keep class com.jcraft.jsch.bc.SignatureEd25519 { *; }
-keep class com.jcraft.jsch.DH** { *; }
-keep class com.jcraft.jsch.UserAuth** { *; }
-keep class com.jcraft.jsch.CipherNone { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn com.sun.jna.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.ietf.jgss.**
-dontwarn org.apache.logging.log4j.**
