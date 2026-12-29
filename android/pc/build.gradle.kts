plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    application
}
kotlin { jvmToolchain(21) }
dependencies {
    implementation(project(":nucleo"))
    implementation("org.jmdns:jmdns:3.6.5")
    testImplementation(kotlin("test"))
    testImplementation(project(":cliente"))
}
application {
    mainClass.set("br.narrador.pc.PrincipalKt")
    applicationDefaultJvmArgs = listOf("-Dnarrador.raiz=${rootDir.parentFile}")
}
tasks.test { useJUnitPlatform() }
