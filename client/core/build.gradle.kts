import java.time.Duration

plugins {
    `java-library`
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

// 同时供 1.21.11（Java 21）与 26.3（Java 25）使用，统一产出 Java 21 字节码。
tasks.withType<JavaCompile>().configureEach {
    options.release = 21
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial", "-Xlint:-this-escape"))
}

base.archivesName = "yuisync-core"

dependencies {
    // Minecraft 自带 Gson，Mod 产物不重复打包。
    implementation("com.google.code.gson:gson:${property("gson_version")}")
    // 纯 Java MP3 解码（MIT，37KB，零原生库）与二维码编码（Apache-2.0）；Mod 侧以 Jar-in-Jar 内嵌。
    implementation("fr.delthas:javamp3:${property("javamp3_version")}")
    implementation("com.google.zxing:core:${property("zxing_version")}")
    testImplementation(platform("org.junit:junit-bom:${property("junit_version")}"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val serverDir = rootProject.projectDir.resolve("../server").normalize()

tasks.test {
    useJUnitPlatform()
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    // 联调读取当前服务端源码；1A 协议变更也必须让 Gradle 重新运行客户端测试。
    inputs.dir(serverDir.resolve("src"))
    inputs.files(fileTree(serverDir) { include("tsconfig*.json", "package*.json") })
    systemProperty("yuisync.serverDir", serverDir.absolutePath)
    // 单用例默认 90 秒硬超时，避免音频流或网络夹具假死拖满整组 10 分钟。
    systemProperty("junit.jupiter.execution.timeout.default", "90 s")
    // 双客户端联调测试需要真实启动 server/ 进程并采样较长时间。
    timeout = Duration.ofMinutes(10)
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
