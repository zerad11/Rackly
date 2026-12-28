# sshj и BouncyCastle находят алгоритмы через рефлексию — не даём R8 их вырезать.
-keep class net.schmizz.** { *; }
-keep class com.hierynomus.** { *; }
-keep class org.bouncycastle.** { *; }
# WireGuard: нативная часть вызывает Java-методы по имени
# gomobile: классы WireGuard-библиотеки вызываются из нативного кода
-keep class go.** { *; }
-keep class wgnet.** { *; }

# Классы JVM, которых нет на Android и которые sshj использует опционально (GSSAPI, JNDI, логирование)
-dontwarn javax.naming.**
-dontwarn org.ietf.jgss.**
-dontwarn org.slf4j.**
-dontwarn sun.security.**
-dontwarn org.bouncycastle.**
-dontwarn net.i2p.crypto.eddsa.**
-ignorewarnings

# Мост JS → Kotlin для терминала
-keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }

# kubeconfig (YAML) и HTTPS
-dontwarn org.snakeyaml.engine.**
-keep class org.snakeyaml.engine.** { *; }
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# JSONata (встроенные исходники com.dashjoin.jsonata): функции $sum, $replace… вызываются через рефлексию
-keep class com.dashjoin.jsonata.** { *; }
