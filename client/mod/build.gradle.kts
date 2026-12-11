plugins {
    id("dev.kikugie.loom-back-compat")
}

val mc = sc.current.version
val (_, javaTarget, fabricApi) = rootProject.file("gradle/minecraft-targets.tsv").readLines()
    .filter { it.isNotBlank() && !it.startsWith("#") }
    .map { it.split('\t') }.single { it.first() == mc }
val target = javaTarget.toInt()

java {
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}
tasks.withType<JavaCompile>().configureEach {
    options.release = target
    options.encoding = "UTF-8"
}

base.archivesName = "yuisync"
version = "${rootProject.version}+mc$mc"
tasks.withType<org.gradle.api.tasks.bundling.AbstractArchiveTask>().configureEach {
    archiveVersion.set("${rootProject.version}-$mc")
}

dependencies {
    minecraft("com.mojang:minecraft:$mc")
    loomx.applyMojangMappings()
    modImplementation("net.fabricmc:fabric-loader:${rootProject.property("fabric_loader_version")}")
    modImplementation("net.fabricmc.fabric-api:fabric-api:$fabricApi")
    // 版本中立核心以 Jar-in-Jar 方式内嵌；Gson 由 Minecraft 自带。
    implementation(project(":core"))
    include(project(":core"))
    // core 的第三方运行时依赖（纯 Java，非 Minecraft 自带）：同样 Jar-in-Jar 内嵌。Gson 由 Minecraft 提供，不打包。
    include("fr.delthas:javamp3:${rootProject.property("javamp3_version")}")
    include("com.google.zxing:core:${rootProject.property("zxing_version")}")
}

tasks.withType<ProcessResources>().configureEach {
    val props = mapOf(
        "version" to project.version.toString(), "mc" to mc, "target" to target,
        "loader" to rootProject.property("fabric_loader_version").toString(),
    )
    inputs.properties(props)
    filesMatching("fabric.mod.json") { expand(props) }
}
