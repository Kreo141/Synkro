plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testRuntimeOnly(libs.junit5.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
}

tasks.test {
    useJUnitPlatform()
    systemProperty(
        "synkro.fixtures.dir",
        rootProject.projectDir.resolve("../../shared/fixtures/json").canonicalPath,
    )
}

tasks.register("testDebugUnitTest") {
    group = "verification"
    description = "Alias for JVM unit tests to match Android module verification commands."
    dependsOn(tasks.test)
}
