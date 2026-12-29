plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    application
}
kotlin { jvmToolchain(21) }
application { mainClass.set("br.narrador.tvteste.PrincipalKt") }
dependencies {
    implementation(project(":cliente"))
    testImplementation(project(":nucleo"))
    testImplementation(kotlin("test"))
}
tasks.test { useJUnitPlatform() }
