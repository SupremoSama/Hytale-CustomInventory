plugins {
    java
    `maven-publish`
}

group = "com.supremosan"
version = "0.1.4"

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
// The mods that run beside CustomInventory on the development server, each built in its sibling project with its
// own wrapper so runServer always installs its current code.
//   -P<key>Dir=<path> / -P<key>Libs=<path>  use a project or jar folder elsewhere (key: trueBackpack, trueHats, trueToolBelt)
//   -Pwithout<Name>=true                    leave that mod out of the run, e.g. -PwithoutTrueHats=true
//   -PskipModBuilds=true                    reuse the last jars (-PskipTrueBackpackBuild=true still skips TrueBackpack's)
class SiblingMod(val name: String, val key: String, defaultDir: String) {
    val dir: File = file(findProperty("${key}Dir") ?: defaultDir)
    val libs: File = file(findProperty("${key}Libs") ?: dir.resolve("build/libs"))
    val installed: Boolean get() = findProperty("without$name") != "true"
}
val siblingMods = listOf(
    SiblingMod("TrueBackpack", "trueBackpack", "../Hytale-TrueBackpack"),
    SiblingMod("TrueHats", "trueHats", "../Hytale-TrueHats"),
    SiblingMod("TrueToolBelt", "trueToolBelt", "../Hytale-TrueToolBelt"),
)

val buildSiblingMods = siblingMods.map { mod ->
    tasks.register<Exec>("build${mod.name}") {
        group = "hytale"
        description = "Builds the ${mod.name} jar in the sibling project."
        onlyIf {
            mod.installed && mod.dir.resolve("build.gradle.kts").isFile && findProperty("skipModBuilds") != "true"
                    && findProperty("skip${mod.name}Build") != "true"
        }
        workingDir = mod.dir
        val windows = System.getProperty("os.name").startsWith("Windows")
        commandLine(
            if (windows) listOf("cmd", "/c", mod.dir.resolve("gradlew.bat").absolutePath)
            else listOf(mod.dir.resolve("gradlew").absolutePath)
        )
        args("jar", "--console=plain")
    }
}

val prepareRunServer = tasks.register("prepareRunServer") {
    group = "hytale"
    description = "Builds and installs CustomInventory, TrueBackpack, TrueHats and TrueToolBelt into the development server."
    dependsOn(tasks.jar, buildSiblingMods)
    doLast {
        check(serverJar.get().isFile) { "Server JAR not found. Set -PhytaleServerJar=<path>." }
        check(assetsZip.get().isFile) { "Assets.zip not found. Set -PhytaleAssetsZip=<path>." }
        copy {
            from(tasks.jar)
            into(runDirectory.resolve("mods"))
            rename { "CustomInventory-dev.jar" }
        }
        // Each sibling mod runs beside CustomInventory: install the jar its build task just made.
        for (mod in siblingMods) {
            val target = runDirectory.resolve("mods/${mod.name}-dev.jar")
            if (!mod.installed) {
                if (target.delete()) logger.lifecycle("${mod.name} left out of this run.")
                continue
            }
            val jar = fileTree(mod.libs) {
                include("${mod.name}-*.jar")
                exclude("*-sources.jar", "*-TRANSMOG.jar")
            }.files.maxByOrNull { it.lastModified() }
            if (jar == null) logger.warn("${mod.name} jar not found in ${mod.libs}: running without it.")
            else copy {
                from(jar)
                into(runDirectory.resolve("mods"))
                rename { target.name }
            }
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
