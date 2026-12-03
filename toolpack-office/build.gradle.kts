import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

plugins {
    id("com.android.library")
    kotlin("android")
    kotlin("plugin.serialization")
}

android {
    namespace = "dev.noema.office"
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
    testBuildType = "release"
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// Pin all runtime inputs so the Android adapter is reproducible and can be audited independently.
val pinnedInputs = linkedMapOf(
    "org.apache.poi:poi:5.4.1" to "da5abf42da4604c5a7bca38956af6e9d6f196d9b6d4cb7eabee4f480b580d505",
    "org.apache.poi:poi-ooxml:5.4.1" to "fd200c9e6f74d704160a97e9d52041995ed87439454530001edd920688f19f53",
    "org.apache.poi:poi-ooxml-lite:5.4.1" to "dc590461efdfcd4f27e2a892737979ab5e30b4132a7adfc7c9e56447b71a45b0",
    "org.apache.xmlbeans:xmlbeans:5.3.0" to "6cc69da3b4d35b83c5e477cd4daba204e44109833e34af2b9a8a2c8788289917",
    "org.apache.commons:commons-compress:1.27.1" to "293d80f54b536b74095dcd7ea3cf0a29bbfc3402519281332495f4420d370d16",
    "commons-io:commons-io:2.18.0" to "f3ca0f8d63c40e23a56d54101c60d5edee136b42d84bfb85bc7963093109cf8b",
    "org.apache.logging.log4j:log4j-api:2.24.3" to "5b4a0a0cd0e751ded431c162442bdbdd53328d1f8bb2bae5fc1bbeee0f66d80f",
    "org.apache.commons:commons-collections4:4.4" to "1df8b9430b5c8ed143d7815e403e33ef5371b2400aadbe9bda0883762e0846d1",
    "commons-codec:commons-codec:1.18.0" to "ba005f304cef92a3dede24a38ad5ac9b8afccf0d8f75839d6c1338634cf7f6e4",
    "org.apache.commons:commons-lang3:3.16.0" to "08709dd74d602b705ce4017d26544210056a4ba583d5b20c09373406fe7a00f8",
    "com.fasterxml:aalto-xml:1.3.3" to "28829eebb36863b058108fa1b9b8b5cfb94c1871346e4a4f73e69e1fe0a5f0f6",
    "org.codehaus.woodstox:stax2-api:4.2.2" to "a61c48d553efad78bc01fffc4ac528bebbae64cbaec170b2a5e39cf61eb51abe",
    "stax:stax-api:1.0.1" to "d1968436fc216c901fb9b82c7e878b50fd1d30091676da95b2edd3a9c0ccf92e",
)

val officeInputs by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

val supplementalSchemaHashes = mapOf(
    "ctcellstyle584etype.xsb" to "17f19e11b9b408aae7b462fa4f2c0fa27d2813b4a3d2aeaec46e905442139b1d",
    "ctcellstyles916dtype.xsb" to "9267a6531886b48a12744b587305f7c286bae684c60e8f93cd65cec8636e4c0c",
    "ctmultileveltypea223type.xsb" to "f63b32bb917686f46ebb45a8acd7d5ca12d79cbbc20b072f991b4dd53feb7816",
    "stdirection2ec0type.xsb" to "e27f6e95701c80258139a250d3ae05ef9f5a4c052be808cad25d1105de5e1442",
    "stmultileveltypebc13type.xsb" to "75bd14173bbbd3c613a20d11fc0f527137806a8ad54a4b05703c55fe85841b82",
)
val schemaDirectory = file("src/main/resources/org/apache/poi/schemas/ooxml/system/ooxml")

val officeJar = layout.buildDirectory.file("office-runtime/noema-office-runtime.jar")
val relocateOfficeRuntime by tasks.registering {
    inputs.files(officeInputs)
    inputs.dir(schemaDirectory)
    inputs.property("supplementalSchemas", supplementalSchemaHashes)
    inputs.property("artifactSha256", pinnedInputs)
    outputs.file(officeJar)
    doLast {
        val schemas = schemaDirectory.listFiles().orEmpty().filter { it.extension == "xsb" }.associateBy { it.name }
        check(schemas.keys == supplementalSchemaHashes.keys)
        for ((name, expected) in supplementalSchemaHashes) {
            val actual = MessageDigest.getInstance("SHA-256").digest(schemas.getValue(name).readBytes()).joinToString("") { "%02x".format(it) }
            check(actual == expected) { "Unexpected SHA-256 for $name" }
        }
        val files = officeInputs.files.associateBy { it.name }
        val resources = sortedMapOf<String, ByteArray>()
        val services = sortedMapOf<String, MutableSet<String>>()
        for ((artifact, expected) in pinnedInputs) {
            val (_, name, version) = artifact.split(':')
            val input = files.getValue("$name-$version.jar")
            val digest = MessageDigest.getInstance("SHA-256").digest(input.readBytes()).joinToString("") { "%02x".format(it) }
            check(digest == expected) { "Unexpected SHA-256 for $artifact" }
            ZipFile(input).use { jar ->
                for (entry in jar.entries().asSequence().filterNot { it.isDirectory }) {
                    val original = entry.name
                    if (original == "module-info.class" || original.startsWith("META-INF/versions/") ||
                        original.startsWith("javax/xml/namespace/") || unusedOfficeClass(original)) continue
                    val nameInJar = relocateName(original)
                    val bytes = jar.getInputStream(entry).use { it.readBytes() }
                    when {
                        nameInJar.endsWith(".class") -> putUnique(resources, nameInJar, relocateClass(bytes))
                        nameInJar.endsWith(".xsb") -> putUnique(resources, nameInJar, bytes)
                        nameInJar.startsWith("org/apache/xmlbeans/") && nameInJar.endsWith(".properties") ->
                            putUnique(resources, nameInJar, bytes)
                        nameInJar.startsWith("META-INF/services/") -> {
                            val providers = services.getOrPut(nameInJar) { sortedSetOf() }
                            bytes.decodeToString().lineSequence().map { it.substringBefore('#').trim() }
                                .filter(String::isNotEmpty)
                                .filterNot { unusedOfficeClass(it.replace('.', '/') + ".class") }
                                .map(::relocateName).forEach(providers::add)
                        }
                        original.contains("LICENSE", ignoreCase = true) || original.contains("NOTICE", ignoreCase = true) ->
                            putUnique(resources, "META-INF/noema-office/licenses/$name-$version/${original.substringAfterLast('/')}", bytes)
                    }
                }
            }
        }
        for ((name, providers) in services) {
            if (providers.isNotEmpty()) putUnique(resources, name, providers.joinToString("\n", postfix = "\n").encodeToByteArray())
        }
        // The legacy API publishes its license in the Maven POM, not inside the JAR.
        putUnique(resources, "META-INF/noema-office/licenses/stax-api-1.0.1/LICENSE",
            resources.getValue("META-INF/noema-office/licenses/commons-io-2.18.0/LICENSE.txt"))
        putUnique(resources, "META-INF/noema-office/sha256.txt", pinnedInputs.entries.joinToString("\n", postfix = "\n") {
            "${it.value}  ${it.key}"
        }.encodeToByteArray())
        check(resources.keys.any { it.endsWith(".xsb") } && "dev/noema/office/stax/XMLInputFactory.class" in resources)
        val output = officeJar.get().asFile
        output.parentFile.mkdirs()
        ZipOutputStream(output.outputStream().buffered()).use { zip ->
            for ((name, bytes) in resources) {
                zip.putNextEntry(ZipEntry(name).apply { time = 315_532_800_000L })
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }
}

dependencies {
    api(project(":core-skills"))
    pinnedInputs.keys.forEach { add(officeInputs.name, it) }
    implementation(files(officeJar).builtBy(relocateOfficeRuntime))
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
}

fun relocateName(value: String): String = value.replace("javax/xml/stream/", "dev/noema/office/stax/")
    .replace("javax.xml.stream.", "dev.noema.office.stax.")

// Native OPC/XMLBeans generation has no digital-signing, timestamp-service, or SVG rendering path.
fun unusedOfficeClass(path: String): Boolean {
    if (!path.endsWith(".class")) return false
    if (path.startsWith("org/apache/poi/poifs/crypt/dsig/")) return true
    val className = path.removeSuffix(".class").substringBefore('$')
    return className == "org/apache/poi/xslf/draw/SVGImageRenderer" || className == "org/apache/poi/xslf/draw/SVGUserAgent"
}

fun putUnique(resources: MutableMap<String, ByteArray>, name: String, content: ByteArray) {
    val previous = resources.putIfAbsent(name, content)
    check(previous == null || previous.contentEquals(content)) { "Duplicate Office runtime entry $name" }
}

// JVM descriptors, names, signatures and literal factory keys are UTF-8 constant-pool entries.
fun relocateClass(bytes: ByteArray): ByteArray {
    val output = ByteArrayOutputStream(bytes.size)
    DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        DataOutputStream(output).use { data ->
            val magic = input.readInt()
            check(magic == 0xCAFEBABE.toInt())
            data.writeInt(magic)
            data.writeInt(input.readInt()) // minor and major versions
            val poolSize = input.readUnsignedShort()
            data.writeShort(poolSize)
            var index = 1
            while (index < poolSize) {
                val tag = input.readUnsignedByte()
                data.writeByte(tag)
                val length = when (tag) {
                    1 -> { data.writeUTF(relocateName(input.readUTF())); 0 }
                    3, 4, 9, 10, 11, 12, 17, 18 -> 4
                    5, 6 -> { index++; 8 }
                    7, 8, 16, 19, 20 -> 2
                    15 -> 3
                    else -> error("Unknown JVM constant-pool tag $tag")
                }
                if (length > 0) data.write(ByteArray(length).also { input.readFully(it) })
                index++
            }
            input.copyTo(data)
        }
    }
    return output.toByteArray()
}
