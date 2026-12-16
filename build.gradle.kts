plugins {
    java
    `maven-publish`
}

group = "com.supremosan"
version = "0.1.2"

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
    withSourcesJar()
}

val serverJar = providers.gradleProperty("hytaleServerJar")
    .orElse(providers.environmentVariable("HYTALE_SERVER_JAR"))
    .orElse(providers.environmentVariable("APPDATA").map {
        "$it/Hytale/install/release/package/game/latest/Server/HytaleServer.jar"
    })
    .map { file(it) }
val assetsZip = providers.gradleProperty("hytaleAssetsZip").map { file(it) }
    .orElse(providers.environmentVariable("HYTALE_ASSETS_ZIP").map { file(it) })
    .orElse(serverJar.map { it.parentFile.parentFile.resolve("Assets.zip") })

dependencies {
    compileOnly(files(serverJar))
}

tasks.withType<JavaCompile>().configureEach { options.encoding = "UTF-8" }

// The manifest's "Version" follows the version above.
tasks.processResources {
    inputs.property("version", version)
    filesMatching("manifest.json") { expand("version" to version) }
}

publishing {
    publications.create<MavenPublication>("maven") { from(components["java"]) }
}

tasks.register("buildToMavenLocal") {
    group = "build"
    description = "Builds CustomInventory and publishes it to the local Maven repository (~/.m2)."
    dependsOn(tasks.build, tasks.publishToMavenLocal)
}

val runDirectory = file(findProperty("serverRunDir") ?: "run")
val trueBackpackLibs = file(findProperty("trueBackpackLibs") ?: "../Hytale-TrueBackpack/build/libs")

val prepareRunServer = tasks.register("prepareRunServer") {
    group = "hytale"
    description = "Builds and installs CustomInventory into the development server."
    dependsOn(tasks.jar)
    doLast {
        check(serverJar.get().isFile) { "Server JAR not found. Set -PhytaleServerJar=<path>." }
        check(assetsZip.get().isFile) { "Assets.zip not found. Set -PhytaleAssetsZip=<path>." }
        copy {
            from(tasks.jar)
            into(runDirectory.resolve("mods"))
            rename { "CustomInventory-dev.jar" }
        }
        // TrueBackpack runs beside CustomInventory: install its last build (run its `jar` task first).
        val trueBackpack = fileTree(trueBackpackLibs) {
            include("TrueBackpack-*.jar")
            exclude("*-sources.jar", "*-TRANSMOG.jar")
        }.files.maxByOrNull { it.lastModified() }
        if (trueBackpack == null) logger.warn("TrueBackpack jar not found in $trueBackpackLibs: running without it.")
        else copy {
            from(trueBackpack)
            into(runDirectory.resolve("mods"))
            rename { "TrueBackpack-dev.jar" }
        }
        runDirectory.resolve("permissions.json").takeUnless { it.exists() }
            ?.writeText("{\"users\":{},\"groups\":{}}\n")
    }
}

tasks.register<JavaExec>("runServer") {
    group = "hytale"
    description = "Runs the local Hytale server with CustomInventory and an interactive console."
    dependsOn(prepareRunServer)
    mainClass = "com.hypixel.hytale.Main"
    classpath = files(serverJar)
    javaLauncher = javaToolchains.launcherFor(java.toolchain)
    workingDir = runDirectory
    standardInput = System.`in`
    maxHeapSize = "4G"
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    findProperty("inventoryGestureTrace")?.let { systemProperty("custominventory.traceGestures", it) }
    argumentProviders.add {
        listOf(
            "--assets", assetsZip.get().absolutePath,
            "--allow-op", "--disable-sentry",
            "--auth-mode", findProperty("serverAuthMode")?.toString() ?: "authenticated",
            "--bind", findProperty("serverBind")?.toString() ?: "127.0.0.1:5520",
        ) + (findProperty("serverBootCommand")?.let { listOf("--boot-command", it.toString()) } ?: emptyList())
    }
}
