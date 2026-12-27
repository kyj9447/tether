# JSch 는 설정 문자열로 알고리즘 클래스를 찾는다.
-keep class com.jcraft.jsch.** { *; }
-dontwarn com.jcraft.jsch.**
-dontwarn org.slf4j.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.ietf.jgss.**
-dontwarn com.sun.jna.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.bouncycastle.**
# JSch 설정이 이름으로 만드는 클래스 (SshCrypto)
-keep class dev.tether.core.ssh.ProbeOnlyNone { *; }
-keep class dev.tether.core.ssh.RefusedAuth { *; }
