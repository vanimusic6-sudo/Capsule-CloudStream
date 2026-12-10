import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { kotlin("jvm") }
version = 11
val sdkRoot = providers.environmentVariable("ANDROID_HOME").orElse(providers.environmentVariable("ANDROID_SDK_ROOT"))
val androidJar = sdkRoot.map { file("$it/platforms/android-35/android.jar") }
val hostJar = rootProject.layout.projectDirectory.file(".ci/host/classes.jar")

kotlin {
    jvmToolchain(17)
    compilerOptions { jvmTarget.set(JvmTarget.JVM_1_8) }
    sourceSets.named("main") { kotlin.srcDir(layout.buildDirectory.dir("generated/catalog")) }
    sourceSets.named("test") { kotlin.srcDir(rootProject.file("tests")) }
}
tasks.withType<JavaCompile>().configureEach { options.release.set(8) }
java {
    sourceCompatibility = JavaVersion.VERSION_1_8
    targetCompatibility = JavaVersion.VERSION_1_8
}
dependencies {
    compileOnly(files(androidJar, hostJar))
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0")
}
tasks.register<JavaExec>("checkRules") {
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.capsule.online.RulesTestKt")
}
tasks.register<Copy>("stageDexClasspath") {
    from(configurations.compileClasspath)
    into(layout.buildDirectory.dir("dex-classpath"))
}
