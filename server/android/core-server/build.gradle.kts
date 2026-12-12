plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(project(":core-events"))
    implementation(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.bundles.ktor.server)
    implementation(libs.bouncycastle.bcprov)
    implementation(libs.bouncycastle.bcpkix)
    implementation(libs.slf4j.api)

    testImplementation(platform(libs.junit5.bom))
    testImplementation(libs.junit5.jupiter)
    testRuntimeOnly(libs.junit5.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(libs.mockk)
    testRuntimeOnly(libs.slf4j.simple)
}

tasks.test {
    useJUnitPlatform()
    systemProperty(
        "synkro.fixtures.dir",
        rootProject.projectDir.resolve("../../shared/fixtures/json").canonicalPath,
    )
    systemProperty(
        "synkro.sbsp.fixtures.dir",
        rootProject.projectDir.resolve("../../shared/fixtures/sbsp").canonicalPath,
    )
}

tasks.register("testDebugUnitTest") {
    group = "verification"
    description = "Alias for JVM unit tests to match Android module verification commands."
    dependsOn(tasks.test)
}

tasks.register<JavaExec>("runM1IntegrationServer") {
    group = "verification"
    description = "Boots the live TLS 1.3 + Ktor CIO M1 E2E integration server harness (test-only)."
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.synkro.server.core.server.e2e.M1IntegrationServerMainKt")
    providers.environmentVariablesPrefixedBy("SYNKRO_E2E_").get().forEach { (key, value) ->
        environment(key, value)
    }
}
