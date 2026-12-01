import java.security.MessageDigest

plugins {
    id("com.android.library")
    kotlin("android")
    kotlin("plugin.serialization")
}

android {
    namespace = "dev.noema.linux"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.jniLibs.keepDebugSymbols.add("**/arm64-v8a/lib*.so")
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    api(project(":core-skills"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.github.mwiede:jsch:2.28.8")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    testImplementation("org.apache.sshd:sshd-core:2.20.1")
    testImplementation("org.apache.sshd:sshd-sftp:2.20.1")
}

val requireBinaries = providers.gradleProperty("noema.linux.requireBinaries").map(String::toBooleanStrict).orElse(false)
val verifyLinuxBinaries by tasks.registering {
    group = "verification"
    description = "Check the distribution-ready Termux engine before packaging Noema Full."
    onlyIf { requireBinaries.get() }
    doLast {
        val runtime = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a").asFile
        val hashes = runtime.resolve("SHA256SUMS.txt")
        check(hashes.isFile) { "Run tools/linux-runtime/fetch-termux-qemu.py before packaging Full." }
        val names = mutableSetOf<String>()
        for (line in hashes.readLines().filter(String::isNotBlank)) {
            val match = Regex("([0-9a-f]{64})  (lib[a-zA-Z0-9_+.-]+\\.so)").matchEntire(line)
                ?: error("Unrecognized QEMU checksum entry: $line")
            val (expected, name) = match.destructured
            check(names.add(name)) { "Duplicate runtime checksum entry: $name" }
            val library = runtime.resolve(name)
            check(library.isFile) { "Missing Linux runtime file: $name" }
            val digest = MessageDigest.getInstance("SHA-256")
            library.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == expected) { "Linux runtime SHA-256 mismatch: $name" }
        }
        check(names.containsAll(listOf("libqemu-system-aarch64.so", "libqemu-img.so"))) { "QEMU executables are missing" }
        check(runtime.listFiles().orEmpty().filter { it.extension == "so" }.map { it.name }.toSet() == names) {
            "Linux runtime has .so files outside the verified manifest"
        }
    }
}
tasks.named("preBuild") { dependsOn(verifyLinuxBinaries) }
