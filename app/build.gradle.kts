import com.android.build.api.artifact.SingleArtifact
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.w3c.dom.Element
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import java.util.jar.JarFile
import java.security.KeyStore
import com.android.aapt.Resources.XmlNode
import java.util.zip.ZipEntry
import javax.xml.parsers.DocumentBuilderFactory

plugins {
    id("com.android.application")
    kotlin("android")
    kotlin("plugin.compose")
    kotlin("plugin.serialization")
}
val officeEnabled = providers.gradleProperty("noema.office").map(String::toBooleanStrict).orElse(true).get()
if (!officeEnabled) layout.buildDirectory.set(layout.projectDirectory.dir("build/office-size-baseline"))

abstract class BundleAppLicense : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceLicense: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceNotice: RegularFileProperty

    @get:OutputDirectory
    abstract val assetDirectory: DirectoryProperty

    @TaskAction
    fun bundle() {
        sourceLicense.get().asFile.copyTo(assetDirectory.file("LICENSE").get().asFile, overwrite = true)
        sourceNotice.get().asFile.copyTo(assetDirectory.file("NOTICE").get().asFile, overwrite = true)
    }
}

fun localSigningValue(property: String, environment: String): String? = providers.gradleProperty("noema.signing.$property")
    .orElse(providers.environmentVariable("NOEMA_SIGNING_$environment"))
    .orNull?.takeIf(String::isNotBlank)

android {
    namespace = "dev.noema.app"
    bundle.language.enableSplit = false
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "dev.noema.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 9
        versionName = "0.1.8"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    flavorDimensions += "distribution"
    productFlavors {
        create("full") { dimension = "distribution" }
        create("play") { dimension = "distribution" }
    }
    if (officeEnabled) sourceSets.getByName("testFull").resources.srcDir(project(":toolpack-office").file("src/test/resources"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    packaging {
        // AndroidX graphics-path ships this library stripped for all supported ABIs.
        jniLibs.keepDebugSymbols.add("**/libandroidx.graphics.path.so")
    }
    val keystore = localSigningValue("storeFile", "STORE_FILE")
    val keystorePassword = localSigningValue("storePassword", "STORE_PASSWORD")
    val releaseAlias = localSigningValue("keyAlias", "KEY_ALIAS")
    val releasePassword = localSigningValue("keyPassword", "KEY_PASSWORD")
    val localReleaseSigning = if (keystore != null && keystorePassword != null && releaseAlias != null && releasePassword != null) {
        signingConfigs.create("localRelease") {
            storeFile = rootProject.file(keystore)
            storePassword = keystorePassword
            keyAlias = releaseAlias
            keyPassword = releasePassword
            enableV2Signing = true
            enableV3Signing = true
        }
    } else null
    buildTypes {
        release {
            localReleaseSigning?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    sourceSets.named("main") {
        kotlin.srcDir(if (officeEnabled) "src/office/kotlin" else "src/noOffice/kotlin")
    }
    if (officeEnabled) {
        sourceSets.named("test") { kotlin.srcDir("src/testOffice/kotlin") }
        sourceSets.named("testFull") { kotlin.srcDir("src/testFullOffice/kotlin") }
    }
}
dependencies {
    // Newer Compose BOMs selected by Lint require compileSdk 37.
    //noinspection GradleDependency
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    // The latest Lifecycle Compose and Navigation Compose AARs require compileSdk 37 and AGP 9.
    //noinspection GradleDependency
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    //noinspection GradleDependency
    implementation("androidx.navigation:navigation-compose:2.9.5")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation(project(":core-skills"))
    implementation(project(":core-agent"))
    implementation(project(":core-storage"))
    implementation(project(":design-system"))
    implementation(project(":toolpack-workspace"))
    implementation(project(":toolpack-device"))
    implementation(project(":toolpack-mcp"))
    implementation(project(":toolpack-web"))
    // Use the 4.x security patch on API 36. OkHttp 5.5.1's Android AAR requires compileSdk 37.
    //noinspection NewerVersionAvailable
    implementation("com.squareup.okhttp3:okhttp:4.12.1")
    if (officeEnabled) implementation(project(":toolpack-office"))
    add("fullImplementation", project(":toolpack-cua"))
    add("fullImplementation", project(":toolpack-linux"))
    testImplementation("junit:junit:4.13.2")
    add("testFullImplementation", "com.squareup.okhttp3:mockwebserver:4.12.1")
    add("testFullImplementation", "com.squareup.okhttp3:okhttp-tls:4.12.1")
    // Keep instrumented tests on the same API 36-compatible BOM as the application.
    //noinspection GradleDependency
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.10.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

val verifyFlavorIsolation = tasks.register("verifyFlavorIsolation") {
    group = "verification"
    description = "Build both debug APKs and verify CUA and Linux isolation."
}
val verifyReleaseFlavorIsolation = tasks.register("verifyReleaseFlavorIsolation") {
    group = "verification"
    description = "Build both minified release APKs and check CUA and Linux DEX and R8 mappings."
}

val cuaComponents = mapOf(
    "NoemaAccessibilityService" to "service",
    "CuaProjectionService" to "service",
    "CuaStopReceiver" to "receiver",
)
// The shared audit reader needs these classes to display existing redacted cards in Play.
val cuaClassName = Regex(
    "dev\\.noema\\.(?:cua\\..+|app\\.(?!CuaAudit(?:Node|Display|ScreenKt)(?:\\\$.*)?$)Cua[^.]+)",
)
// The shared DeepLinkTarget.LinuxCenter wire marker has no implementation in Play.
val linuxClassName = Regex("(?:dev\\.noema\\.(?:linux\\..+|app\\.(?:Linux|LocalMcp|OfflineStdioPool)[^.]*)|com\\.jcraft\\.jsch\\..+)")
val linuxRuntime = rootProject.layout.projectDirectory.dir("toolpack-linux/src/main/jniLibs/arm64-v8a")
val linuxRequired = providers.gradleProperty("noema.linux.requireBinaries").map(String::toBooleanStrict).orElse(false)
val cuaManifestPermissions = setOf(
    "android.permission.SYSTEM_ALERT_WINDOW",
    "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION",
)

androidComponents.onVariants { variant ->
    val name = variant.name
    val variantSuffix = name.replaceFirstChar { it.uppercase() }
    val appLicense = tasks.register<BundleAppLicense>("bundle${variantSuffix}AppLicense") {
        sourceLicense.set(rootProject.layout.projectDirectory.file("LICENSE"))
        sourceNotice.set(rootProject.layout.projectDirectory.file("NOTICE"))
    }
    variant.sources.assets?.addGeneratedSourceDirectory(appLicense, BundleAppLicense::assetDirectory)
    val full = variant.productFlavors.any { it.second == "full" }
    if (full) {
        // Android executes the JNI-packaged QEMU program from nativeLibraryDir.
        variant.packaging.jniLibs.useLegacyPackaging.set(true)
        variant.packaging.jniLibs.keepDebugSymbols.add("**/arm64-v8a/lib*.so")
    }
    val release = variant.buildType == "release"
    val apkDir = variant.artifacts.get(SingleArtifact.APK)
    val apkLoader = variant.artifacts.getBuiltArtifactsLoader()
    val manifestFile = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
    val mapping = if (release) variant.artifacts.get(SingleArtifact.OBFUSCATION_MAPPING_FILE) else null
    val classpaths = listOf("CompileClasspath", "RuntimeClasspath").map { suffix ->
        configurations.named(name + suffix)
    }
    val checkVariant = tasks.register("verify" + variantSuffix + "Isolation") {
        inputs.dir(apkDir)
        inputs.file(manifestFile)
        if (mapping != null) inputs.file(mapping)
        doLast {
            for (classpath in classpaths) {
                val components = classpath.get().incoming.resolutionResult.allComponents.map { it.id }
                val projects = components.filterIsInstance<ProjectComponentIdentifier>().map { it.projectPath }
                check((":toolpack-cua" in projects) == full) { "Unexpected CUA dependency in " + classpath.name }
                check((":toolpack-linux" in projects) == full) { "Unexpected Linux dependency in " + classpath.name }
                val hasSsh = components.filterIsInstance<ModuleComponentIdentifier>().any {
                    it.group == "com.github.mwiede" && it.module == "jsch"
                }
                check(if (full) hasSsh || classpath.name.endsWith("CompileClasspath") else !hasSsh) {
                    "Unexpected SSH dependency in " + classpath.name
                }
                check((":toolpack-office" in projects) == officeEnabled) { "Unexpected Office dependency in " + classpath.name }
                check(components.filterIsInstance<ModuleComponentIdentifier>().none {
                    it.group == "androidx.compose.material" && it.module.startsWith("material-icons-extended")
                }) { "Extended icon library in " + classpath.name }
                check(components.filterIsInstance<ModuleComponentIdentifier>().none { it.group == "androidx.appcompat" }) {
                    "AppCompat dependency in " + classpath.name
                }
            }
            val androidNs = "http://schemas.android.com/apk/res/android"
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            val xml = factory.newDocumentBuilder().parse(manifestFile.get().asFile)
            val appElement = xml.getElementsByTagName("application").item(0) as Element
            check(appElement.getAttributeNS(androidNs, "allowBackup") == "false")
            check(appElement.getAttributeNS(androidNs, "extractNativeLibs") == full.toString()) {
                "$name: native extraction must match the Full runtime policy"
            }
            val sdk = xml.getElementsByTagName("uses-sdk").item(0) as Element
            check(sdk.getAttributeNS(androidNs, "minSdkVersion") == "26")
            check(sdk.getAttributeNS(androidNs, "targetSdkVersion") == "36")
            val manifestElements = xml.getElementsByTagName("*").let { nodes ->
                (0 until nodes.length).map { nodes.item(it) as Element }
            }
            val permissions = manifestElements.filter { it.tagName.startsWith("uses-permission") }
                .mapTo(mutableSetOf()) { it.getAttributeNS(androidNs, "name") }
            check(permissions.none { it.startsWith("android.permission.READ_MEDIA_") || it.endsWith("_EXTERNAL_STORAGE") }) {
                "$name: media picker must use per-item URI grants"
            }
            for (permission in cuaManifestPermissions) {
                check((permission in permissions) == full) { "$name: unexpected $permission" }
            }
            check(("android.permission.ACCESS_NETWORK_STATE" in permissions) == full) {
                "$name: unexpected Linux NAT DNS permission"
            }
            for ((shortName, tag) in cuaComponents) {
                val element = manifestElements.singleOrNull {
                    it.tagName == tag && it.getAttributeNS(androidNs, "name") == "dev.noema.cua.$shortName"
                }
                check((element != null) == full) { "$name: unexpected $shortName component" }
                if (element != null) {
                    val accessibility = shortName == "NoemaAccessibilityService"
                    check(element.getAttributeNS(androidNs, "exported") == accessibility.toString())
                    if (accessibility) {
                        check(element.getAttributeNS(androidNs, "permission") == "android.permission.BIND_ACCESSIBILITY_SERVICE")
                    }
                    if (shortName == "CuaProjectionService") {
                        check(element.getAttributeNS(androidNs, "foregroundServiceType") == "mediaProjection")
                    }
                }
            }
            if (!full) {
                check("android.permission.HIDE_OVERLAY_WINDOWS" !in permissions) { "$name: CUA overlay permission" }
                val manifest = manifestFile.get().asFile.readText()
                check(listOf("BIND_ACCESSIBILITY_SERVICE", "android.accessibilityservice", "mediaProjection", "dev.noema.cua")
                    .none(manifest::contains)) { "$name: CUA entry point in merged manifest" }
            }
            val built = checkNotNull(apkLoader.load(apkDir.get())) { "$name: missing APK output metadata" }
            check(built.variantName == name) { "$name: unexpected APK metadata variant ${built.variantName}" }
            val apk = built.elements.single().path.toFile()
            check(apk.isFile && apk.extension == "apk") { "$name: metadata has no built APK" }
            val dexClasses = ZipFile(apk).use { zip ->
                check(zip.getEntry("assets/LICENSE") != null && zip.getEntry("assets/NOTICE") != null) {
                    "$name: APK is missing the license or third-party notices"
                }
                check((zip.getEntry("assets/noema-licenses/jsch-LICENSE.txt") != null) == full) {
                    "$name: unexpected JSch license packaging"
                }
                val nativeNames = linuxRuntime.asFile.listFiles().orEmpty().filter { it.extension == "so" }.map { it.name }
                for (binary in nativeNames + listOf("libqemu-system-aarch64.so", "libqemu-img.so")) {
                    val entry = zip.getEntry("lib/arm64-v8a/$binary")
                    if (!full) check(entry == null) { "$name: Linux runtime binary in Play: $binary" }
                    else if (linuxRequired.get() || binary in nativeNames) {
                        check(entry != null && entry.method == ZipEntry.DEFLATED) {
                            "$name: $binary must be packaged for extraction"
                        }
                    }
                }
                val hasRuntimeMetadata = zip.getEntry("assets/noema-linux/termux-qemu-provenance.json") != null
                check(if (full) !linuxRequired.get() || hasRuntimeMetadata else !hasRuntimeMetadata) {
                    "$name: unexpected Linux runtime metadata"
                }
                zip.entries().asSequence().filter { it.name.matches(Regex("classes[0-9]*\\.dex")) }
                    .flatMap { entry -> zip.getInputStream(entry).use { readDexClassNames(it.readBytes()) }.asSequence() }
                    .toSet()
            }
            check(dexClasses.isNotEmpty()) { "$name: APK contains no readable DEX classes" }
            val mappedCua = mapping?.get()?.asFile?.useLines { lines ->
                lines.filter { it.isNotEmpty() && !it[0].isWhitespace() && it.endsWith(':') }
                    .mapNotNull { line ->
                        val original = line.substringBefore(" -> ")
                        val renamed = line.substringAfter(" -> ", "").dropLast(1)
                        renamed.takeIf { it.isNotEmpty() && cuaClassName.matches(original) }
                    }.toSet()
            }.orEmpty()
            val mappedLinux = mapping?.get()?.asFile?.useLines { lines ->
                lines.filter { it.isNotEmpty() && !it[0].isWhitespace() && it.endsWith(':') }
                    .filter { linuxClassName.matches(it.substringBefore(" -> ")) }
                    .map { it.substringAfter(" -> ").dropLast(1) }.toSet()
            }.orEmpty()
            if (full) {
                check(cuaComponents.keys.all { "dev.noema.cua.$it" in dexClasses }) {
                    "$name: full APK is missing a CUA system component class"
                }
                check(!release || mappedCua.any(dexClasses::contains)) { "$name: R8 mapping has no surviving CUA class" }
                check(if (release) mappedLinux.any(dexClasses::contains) else dexClasses.any(linuxClassName::matches)) {
                    "$name: Full APK is missing the Linux runtime classes"
                }
            } else {
                check(mappedCua.isEmpty() && dexClasses.none(cuaClassName::matches)) {
                    "$name: Play contains CUA classes in DEX or the R8 input mapping"
                }
                check(mappedLinux.isEmpty() && dexClasses.none(linuxClassName::matches)) {
                    "$name: Play contains Linux or local MCP classes in DEX or the R8 input mapping"
                }
            }
            logger.lifecycle("{} verified (SDK 26/36, allowBackup=false, CUA={}, Linux={}, Office={}, picker uses URI grants)",
                apk.name, full, full, officeEnabled)
        }
    }
    (if (release) verifyReleaseFlavorIsolation else verifyFlavorIsolation).configure { dependsOn(checkVariant) }
}

// Inspect the actual signed delivery bundle, including its protobuf manifest and embedded R8 mapping.
androidComponents.onVariants(androidComponents.selector().withName("playRelease")) { variant ->
    val bundle = variant.artifacts.get(SingleArtifact.BUNDLE)
    val verify = tasks.register("verifyPlayReleaseBundle") {
        group = "verification"
        inputs.file(bundle)
        dependsOn("verifyPlayReleaseIsolation")
        doLast {
            val certificate = android.signingConfigs.findByName("localRelease")?.let { signing ->
                val store = KeyStore.getInstance(checkNotNull(signing.storeFile), checkNotNull(signing.storePassword).toCharArray())
                checkNotNull(store.getCertificate(checkNotNull(signing.keyAlias)))
            }
            JarFile(bundle.get().asFile, true).use { jar ->
                val entries = jar.entries().asSequence().filterNot { it.isDirectory }.toList()
                check(entries.map { it.name }.distinct().size == entries.size)
                val buffer = ByteArray(65536)
                for (entry in entries.filterNot { it.name.startsWith("META-INF/") }) {
                    jar.getInputStream(entry).use { data -> while (data.read(buffer) != -1) { /* JAR signature verification */ } }
                    if (certificate != null) check(entry.codeSigners?.all { it.signerCertPath.certificates.first() == certificate } == true &&
                        !entry.codeSigners.isNullOrEmpty()) { "Unexpected or absent release signature on " + entry.name }
                }
                val dex = entries.filter { it.name.matches(Regex("base/dex/classes[0-9]*\\.dex")) }
                    .flatMap { jar.getInputStream(it).use { stream -> readDexClassNames(stream.readBytes()) } }
                check(dex.isNotEmpty() && dex.none { cuaClassName.matches(it) || linuxClassName.matches(it) })
                val mapping = checkNotNull(jar.getJarEntry("BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map"))
                jar.getInputStream(mapping).bufferedReader().useLines { lines ->
                    check(lines.filter { it.endsWith(':') && !it.startsWith(' ') }.none {
                        val name = it.substringBefore(" -> ")
                        cuaClassName.matches(name) || linuxClassName.matches(name)
                    }) { "Full-only class found in bundle mapping" }
                }
                val runtimeNames = linuxRuntime.asFile.list().orEmpty().toSet()
                check(entries.none { entry -> entry.name.startsWith("base/assets/noema-linux/") ||
                    (entry.name.startsWith("base/lib/") && entry.name.substringAfterLast('/') in runtimeNames) })
                val manifest = jar.getInputStream(checkNotNull(jar.getJarEntry("base/manifest/AndroidManifest.xml"))).use(XmlNode::parseFrom)
                fun checkElement(node: XmlNode) {
                    if (!node.hasElement()) return
                    val element = node.element
                    for (attr in element.attributeList) check(!attr.value.startsWith("dev.noema.cua.") &&
                        attr.value !in cuaManifestPermissions && attr.value !in setOf("android.permission.BIND_ACCESSIBILITY_SERVICE",
                            "android.permission.HIDE_OVERLAY_WINDOWS", "android.accessibilityservice", "mediaProjection")) {
                        "Full-only system entry in Play bundle"
                    }
                    element.childList.forEach(::checkElement)
                }
                check(manifest.hasElement() && manifest.element.name == "manifest")
                checkElement(manifest)
            }
            logger.lifecycle("Play AAB isolation verified. Release certificate verified: ${certificate != null}")
        }
    }
    tasks.matching { it.name == "bundlePlayRelease" }.configureEach { finalizedBy(verify) }
}

// DEX class_defs points through type_ids and string_ids to definitions, without counting references.
fun readDexClassNames(bytes: ByteArray): List<String> {
    val dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    check(bytes.size >= 0x70 && bytes.decodeToString(0, 4) == "dex\n") { "Invalid DEX header" }
    val stringIds = dex.getInt(0x3c)
    val typeIds = dex.getInt(0x44)
    val classCount = dex.getInt(0x60)
    val classDefs = dex.getInt(0x64)
    check(classCount >= 0 && classDefs >= 0 && classDefs.toLong() + 32L * classCount <= bytes.size) {
        "Invalid DEX class_defs section"
    }
    return List(classCount) { index ->
        val typeIndex = dex.getInt(classDefs + 32 * index)
        val stringIndex = dex.getInt(typeIds + 4 * typeIndex)
        var cursor = dex.getInt(stringIds + 4 * stringIndex)
        while (bytes[cursor++].toInt() and 0x80 != 0) Unit // ULEB128 UTF-16 length
        val start = cursor
        while (bytes[cursor].toInt() != 0) cursor++
        bytes.decodeToString(start, cursor).removePrefix("L").removeSuffix(";").replace('/', '.')
    }
}
