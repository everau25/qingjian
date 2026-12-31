import com.android.build.api.artifact.SingleArtifact
import java.util.Properties
import javax.inject.Inject
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.ExecOperations
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.w3c.dom.Element

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.androidx.room)
}

val ledgerAbi = providers.gradleProperty("ledgerAbi").getOrElse("arm64-v8a")
require(ledgerAbi == "arm64-v8a") { "Unsupported ledger ABI: $ledgerAbi" }

val appId = providers.gradleProperty("ledgerAppId").getOrElse("com.evenau25.qingjian")
val appVersionCode = providers.gradleProperty("qingjianVersionCode").map(String::toInt).getOrElse(10)
val appVersionName = providers.gradleProperty("qingjianVersionName").getOrElse("1.3.2")

abstract class PrepareV6Assets : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Input
    abstract val targetAbi: Property<String>

    @get:Internal
    abstract val pythonExecutable: Property<String>

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val v6AssetsScript: RegularFileProperty

    @get:Input
    abstract val runtimeCoordinates: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val v6Inputs: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun prepare() {
        val coordinates = temporaryDir.resolve("coordinates.txt")
        coordinates.writeText(runtimeCoordinates.get().joinToString("\n"), Charsets.UTF_8)
        execOperations.exec {
            commandLine(
                pythonExecutable.get(),
                v6AssetsScript.get().asFile.absolutePath,
                "--output",
                outputDirectory.get().asFile.absolutePath,
                "--abi",
                targetAbi.get(),
                "--coordinates",
                coordinates.absolutePath,
            )
        }
    }
}

abstract class VerifyMergedManifestTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:Input
    abstract val variantName: Property<String>

    @TaskAction
    fun verify() {
        val manifestFile = mergedManifest.get().asFile
        if (!manifestFile.isFile) {
            throw GradleException("Merged AndroidManifest.xml not found for ${variantName.get()}: ${manifestFile.absolutePath}")
        }
        val rawText = manifestFile.readText(Charsets.UTF_8)
        val uncommentedText = rawText.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "")
        val forbiddenPermissions = listOf(
            "INTERNET",
            "ACCESS_NETWORK_STATE",
            "ACCESS_WIFI_STATE",
            "BIND_ACCESSIBILITY_SERVICE",
            "BIND_NOTIFICATION_LISTENER_SERVICE",
            "READ_SMS",
            "RECEIVE_SMS",
            "QUERY_ALL_PACKAGES",
            "USE_EXACT_ALARM",
        )
        val forbiddenDeclarations = listOf(
            "android.accessibilityservice.AccessibilityService",
            "android.service.notification.NotificationListenerService",
            "shizuku",
        )

        val violations = mutableListOf<String>()

        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        var usesPermissionCount = 0

        val allNodes = doc.getElementsByTagName("*")
        for (i in 0 until allNodes.length) {
            val el = allNodes.item(i) as? Element ?: continue
            val tag = el.tagName
            if (tag == "uses-permission" || tag == "uses-permission-sdk-23" || tag == "permission") {
                if (tag.startsWith("uses-permission")) usesPermissionCount++
                val permName = el.getAttributeNS(androidNs, "name").ifBlank { el.getAttribute("android:name") }
                for (forbidden in forbiddenPermissions) {
                    if (permName.equals(forbidden, ignoreCase = true) ||
                        permName.endsWith(".$forbidden", ignoreCase = true)
                    ) {
                        violations += "Forbidden <$tag>: $permName"
                    }
                }
            }
            val attrPerm = el.getAttributeNS(androidNs, "permission").ifBlank { el.getAttribute("android:permission") }
            if (attrPerm.isNotBlank()) {
                for (forbidden in forbiddenPermissions) {
                    if (attrPerm.equals(forbidden, ignoreCase = true) ||
                        attrPerm.endsWith(".$forbidden", ignoreCase = true)
                    ) {
                        violations += "Forbidden android:permission on <$tag>: $attrPerm"
                    }
                }
            }
        }

        val lowerRaw = uncommentedText.lowercase()
        for (forbidden in forbiddenPermissions) {
            val token = "android.permission.${forbidden.lowercase()}"
            if (token in lowerRaw) {
                val entry = "Forbidden permission token in merged manifest text: android.permission.$forbidden"
                if (entry !in violations) violations += entry
            }
        }
        for (decl in forbiddenDeclarations) {
            if (decl.lowercase() in lowerRaw) {
                violations += "Forbidden declaration in merged manifest: $decl"
            }
        }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "Merged manifest redline check FAILED for variant '${variantName.get()}' (${manifestFile.absolutePath}):\n" +
                    violations.distinct().joinToString("\n") { "  - $it" },
            )
        }
        logger.lifecycle(
            "PASS [verifyMergedManifest:${variantName.get()}]: $usesPermissionCount uses-permission entries, 0 forbidden permissions/declarations.",
        )
    }
}

class RobolectricOfflineSdkArgProvider(
    @get:Input
    val sdk34Coordinate: String,
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    val sdk34Jars: FileCollection,
    @get:Input
    val sdk35Coordinate: String,
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    val sdk35Jars: FileCollection,
    @get:Internal
    val depsPropertiesFile: Provider<RegularFile>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> {
        val sdk34Jar = sdk34Jars.singleFile
        val sdk35Jar = sdk35Jars.singleFile
        val sdk34Version = sdk34Coordinate.substringAfterLast(':')
        val sdk35Version = sdk35Coordinate.substringAfterLast(':')
        require(sdk34Jar.isFile && sdk34Version in sdk34Jar.name) {
            "Expected Robolectric SDK 34 JAR ($sdk34Version), got: ${sdk34Jar.absolutePath}"
        }
        require(sdk35Jar.isFile && sdk35Version in sdk35Jar.name) {
            "Expected Robolectric SDK 35 JAR ($sdk35Version), got: ${sdk35Jar.absolutePath}"
        }
        val propsFile = depsPropertiesFile.get().asFile
        propsFile.parentFile?.mkdirs()
        val props = Properties().apply {
            setProperty(sdk34Coordinate, sdk34Jar.absolutePath)
            setProperty(sdk35Coordinate, sdk35Jar.absolutePath)
        }
        propsFile.outputStream().use { out ->
            props.store(out, "Robolectric offline SDK JAR mappings generated by Gradle")
        }
        return listOf(
            "-Drobolectric.offline=true",
            "-Drobolectric-deps.properties=${propsFile.absolutePath}",
        )
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

android {
    namespace = "com.evenau25.qingjian"
    compileSdk = 36

    bundle {
        language {
            enableSplit = false
        }
    }

    defaultConfig {
        applicationId = appId
        minSdk = 30
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        buildConfigField("String", "LOCAL_OCR_ENGINE", "\"paddle-v6-tiny\"")
        buildConfigField("String", "LOCAL_OCR_LABEL", "\"PaddleOCR V6 Tiny\"")

        ndk {
            abiFilters += ledgerAbi
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/LICENSE*.md",
            )
        }
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
        checkDependencies = false
        disable += setOf("GradleDependency", "AndroidGradlePluginVersion")
    }

    buildTypes {
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

val robolectricSdk34 = configurations.create("robolectricSdk34") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val robolectricSdk35 = configurations.create("robolectricSdk35") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val robolectricSdk34Coordinate =
    "org.robolectric:android-all-instrumented:${libs.versions.robolectricAndroidAllSdk34.get()}"
val robolectricSdk35Coordinate =
    "org.robolectric:android-all-instrumented:${libs.versions.robolectricAndroidAllSdk35.get()}"
val robolectricDepsPropertiesFile =
    layout.buildDirectory.file("robolectric/robolectric-deps.properties")

tasks.withType<Test>().configureEach {
    jvmArgumentProviders.add(
        RobolectricOfflineSdkArgProvider(
            sdk34Coordinate = robolectricSdk34Coordinate,
            sdk34Jars = robolectricSdk34,
            sdk35Coordinate = robolectricSdk35Coordinate,
            sdk35Jars = robolectricSdk35,
            depsPropertiesFile = robolectricDepsPropertiesFile,
        ),
    )
    listOf("pbt.iterations", "pbt.seed").forEach { prop ->
        val value = providers.systemProperty(prop).orNull ?: providers.gradleProperty(prop).orNull
        if (value != null) {
            systemProperty(prop, value)
        }
    }
}

val verifyMergedManifest = tasks.register("verifyMergedManifest") {
    group = "verification"
    description = "Verifies all merged AndroidManifest.xml files contain zero forbidden permissions or declarations."
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercase() }

        val assetsTask = tasks.register<PrepareV6Assets>("prepare${capName}V6Assets") {
            targetAbi.set(ledgerAbi)
            pythonExecutable.set(providers.gradleProperty("ledgerPython").orElse("python"))
            v6AssetsScript.set(rootProject.layout.projectDirectory.file("scripts/prepare-v6-assets.py"))
            runtimeCoordinates.set(
                providers.provider {
                    configurations.getByName("${variant.name}RuntimeClasspath")
                        .incoming.resolutionResult.allComponents
                        .mapNotNull { it.moduleVersion?.let { id -> "${id.group}:${id.name}:${id.version}" } }
                        .distinct()
                        .sorted()
                },
            )
            v6Inputs.from(
                rootProject.file("LICENSE"),
                rootProject.file("NOTICE.md"),
                rootProject.file("third_party/ocr-runtime/config/upstream-lock.json"),
                rootProject.file("third_party/ocr-runtime/config/ledger-v6-runtime-lock.json"),
                rootProject.file("third_party/ocr-runtime/config/paddle-sdk.gradle.kts"),
                rootProject.fileTree("third_party/ocr-runtime/licenses"),
                rootProject.fileTree(".tools/ocr-ab/sdk/src/main"),
                rootProject.file(".tools/ocr-ab/sdk/LICENSE"),
                rootProject.file(".tools/ocr-ab/sdk/proguard-rules.pro"),
                rootProject.fileTree(".tools/ocr-ab/v6-assets"),
                rootProject.fileTree(".tools/ocr-native") { include("*-$ledgerAbi.aar") },
            )
            outputDirectory.set(layout.buildDirectory.dir("generated/v6Assets/${variant.name}"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(assetsTask, PrepareV6Assets::outputDirectory)

        val verifyVariantManifest = tasks.register<VerifyMergedManifestTask>("verify${capName}MergedManifest") {
            group = "verification"
            description = "Verifies merged AndroidManifest.xml for variant '${variant.name}'."
            mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
            variantName.set(variant.name)
        }
        verifyMergedManifest.configure {
            dependsOn(verifyVariantManifest)
        }
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":domain"))
    implementation(project(":paddle-ocr-sdk"))
    for (runtime in listOf("onnxruntime-reduced", "opencv-minimal")) {
        implementation(
            files(
                rootProject.file(".tools/ocr-native/$runtime-$ledgerAbi.aar").also {
                    require(it.isFile) { "Run scripts/prepare-ledger-build.py before Gradle" }
                },
            ),
        )
    }

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.junit)
    testImplementation(libs.kotest.property)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    robolectricSdk34(libs.robolectric.android.all.sdk34)
    robolectricSdk35(libs.robolectric.android.all.sdk35)
}
