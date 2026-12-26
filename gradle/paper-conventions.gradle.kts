import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.language.jvm.tasks.ProcessResources
import java.util.jar.JarFile
import java.util.jar.JarInputStream

val minecraftVersion = extra["minecraftVersion"] as String
val javaRelease = extra["javaRelease"] as Int

repositories {
    maven("https://repo.papermc.io/repository/maven-public/") {
        name = "papermc"
    }
}

configure<JavaPluginExtension> {
    toolchain.languageVersion.set(JavaLanguageVersion.of(javaRelease))
}
tasks.withType<JavaCompile>().configureEach { options.release.set(javaRelease) }

configure<SourceSetContainer> {
    named("main") {
        java.srcDir(rootProject.file("paper/shared/src/main/java"))
        resources.srcDir(rootProject.file("paper/shared/src/main/resources"))
    }
    named("test") {
        java.srcDir(rootProject.file("paper/shared/src/test/java"))
    }
}

val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")
dependencies.add("testImplementation", catalog.findLibrary("junit").get())
dependencies.add("testRuntimeOnly", catalog.findLibrary("junit-platform-launcher").get())
tasks.withType<Test>().configureEach { useJUnitPlatform() }

// Compile against and embed the pure Java modules; no separate runtime installation needed.
for (module in listOf(":common", ":protocol", ":api", ":api-paper")) {
    evaluationDependsOn(module)
    dependencies.add("implementation", dependencies.project(module))
    val moduleOutput = project(module).extensions.getByType<SourceSetContainer>()["main"].output
    tasks.named<Jar>("jar") { from(moduleOutput) }
    tasks.named<Jar>("sourcesJar") {
        from(project(module).extensions.getByType<SourceSetContainer>()["main"].allSource)
    }
}

tasks.named<ProcessResources>("processResources") {
    val values = mapOf("version" to project.version.toString(), "minecraft_version" to minecraftVersion)
    inputs.properties(values)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") { expand(values) }
}

tasks.withType<Jar>().configureEach {
    archiveBaseName.set("manhunt-universal-paper")
    archiveAppendix.set("mc$minecraftVersion")
}

// Keep ASM and jdk.attach out of Paper's plugin class loader, including when Paper remaps the plugin.
val agentProject = project(":agent-$minecraftVersion")
evaluationDependsOn(agentProject.path)
dependencies.add("testImplementation", dependencies.project(mapOf("path" to agentProject.path)))
tasks.named<Jar>("jar") {
    manifest.attributes("Premain-Class" to "com.caxture.manhuntuniversal.recovery.EmbeddedAgent")
    from(agentProject.tasks.named<Jar>("jar").flatMap { it.archiveFile }) {
        into("META-INF/mhu")
        rename { "recovery-agent.jar" }
    }
}

val verifyEmbeddedAgent = tasks.register("verifyEmbeddedAgent") {
    group = "verification"
    val pluginJar = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    val productVersion = project.version.toString()
    inputs.file(pluginJar)
    doLast {
        JarFile(pluginJar.get().asFile).use { plugin ->
            fun entryPoint(name: String) = name.replace('.', '/') + ".class"
            val premain = plugin.manifest.mainAttributes.getValue("Premain-Class")
            check(plugin.getJarEntry(entryPoint(premain)) != null)
            check(plugin.getJarEntry("org/objectweb/asm/ClassReader.class") == null)
            val payload = requireNotNull(plugin.getJarEntry("META-INF/mhu/recovery-agent.jar"))
            JarInputStream(plugin.getInputStream(payload)).use { agent ->
                val attributes = agent.manifest.mainAttributes
                check(attributes.getValue("Minecraft-Version") == minecraftVersion)
                check(attributes.getValue("Implementation-Version") == productVersion)
                check(attributes.getValue("Can-Retransform-Classes") == "true")
                val entries = generateSequence { agent.nextJarEntry?.name }.toSet()
                for (key in listOf("Main-Class", "Agent-Class", "Premain-Class")) {
                    check(entryPoint(attributes.getValue(key)) in entries) { "Missing embedded $key" }
                }
                check("org/objectweb/asm/ClassReader.class" in entries)
                check("com/caxture/manhuntuniversal/agent/Journal.class" in entries)
            }
        }
    }
}
tasks.named("check") { dependsOn(verifyEmbeddedAgent) }

