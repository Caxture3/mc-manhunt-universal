plugins { java }
java { toolchain.languageVersion.set(JavaLanguageVersion.of(21)) }
sourceSets.main { java.srcDir(rootProject.file("agent/shared/src/main/java")) }
dependencies { implementation(libs.asm) }
tasks.jar {
    archiveBaseName.set("manhunt-universal-recovery-agent-mc1.21.11")
    manifest.attributes("Premain-Class" to "com.caxture.manhuntuniversal.agent.RecoveryAgent",
        "Agent-Class" to "com.caxture.manhuntuniversal.agent.RecoveryAgent",
        "Main-Class" to "com.caxture.manhuntuniversal.agent.AttachHelper",
        "Can-Retransform-Classes" to "true",
        "Minecraft-Version" to "1.21.11", "Implementation-Version" to project.version)
    from(configurations.runtimeClasspath.get().map { zipTree(it) }) { include("org/objectweb/asm/**") }
}
