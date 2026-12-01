# Dynamic Island 1.0.0 (Mai)
Build: JAVA_HOME=/home/box/sdk/jdk21 ./gradlew assembleRelease  -> app/build/outputs/apk/release/app-release.apk
Copy to /workspace/DynamicIsland-1.0.0.apk. Signing key + passwords: /workspace/dynamic-island-keys (keep it; needed for updates).
Screenshots (JVM layoutlib via Paparazzi, no KVM on box): ./gradlew recordPaparazziDebug -> app/src/test/snapshots/images
Native Kotlin, no libraries, minSdk 23, targetSdk 36. Default pill color hot pink #FF2D8A with gradient.
