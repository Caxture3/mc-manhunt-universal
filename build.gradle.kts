import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.api.tasks.compile.JavaCompile

plugins { base }

allprojects {
    group = rootProject.group
    version = rootProject.version

    repositories {
        mavenCentral {
            content { excludeGroup("io.papermc.paper") }
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
    }

    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }

    plugins.withId("java") {
        extensions.configure<JavaPluginExtension> { withSourcesJar() }
    }
}

// Run once at the end of a development round, before the two independent builds.
tasks.register("bumpPatch") {
    group = "release"
    doLast {
        val properties = rootProject.file("gradle.properties")
        val current = project.version.toString()
        val head = providers.exec { commandLine("git", "show", "HEAD:gradle.properties") }
            .standardOutput.asText.get().lineSequence().single { it.startsWith("version=") }
        if (head != "version=$current") {
            logger.lifecycle("Version already updated for this round: $current")
            return@doLast
        }
        val next = current.substringBeforeLast('.') + "." + Math.incrementExact(current.substringAfterLast('.').toInt())
        for (file in listOf(properties, rootProject.file("README.md"))) {
            val source = file.readText()
            file.writeText(if (file == properties) source.replace(head, "version=$next")
                else source.replace("当前版本 $current", "当前版本 $next").replace("-$current.jar", "-$next.jar"))
        }
        logger.lifecycle("Product version $next")
    }
}

// Root lifecycle tasks cover every module selected in settings.gradle.kts.
tasks.named("assemble") { dependsOn(subprojects.map { "${it.path}:assemble" }) }
tasks.named("check") { dependsOn(subprojects.map { "${it.path}:check" }) }
tasks.named("clean") { dependsOn(subprojects.map { "${it.path}:clean" }) }

