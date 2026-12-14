import java.io.File
import java.io.StringReader
import java.util.Properties
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

val semverRegex = Regex("""^\d+\.\d+\.\d+(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$""")
val positiveIntegerRegex = Regex("""^[1-9]\d*$""")

val versionPropertiesText = providers.fileContents(
    rootProject.layout.projectDirectory.file("version.properties")
).asText.orNull ?: throw GradleException(
    "Missing repository-root version.properties. Expected VERSION_NAME and VERSION_CODE."
)
val versionProperties = Properties().apply {
    StringReader(versionPropertiesText).use(::load)
}

fun versionProperty(name: String): String = versionProperties.getProperty(name)
    ?.takeIf { it.isNotBlank() }
    ?: throw GradleException(
        "Repository-root version.properties is missing or blank for '$name'."
    )

val appVersionName = versionProperty("VERSION_NAME").also { version ->
    if (!semverRegex.matches(version)) {
        throw GradleException(
            "Repository-root version.properties has invalid VERSION_NAME '$version'. " +
                "Expected SemVer matching ${semverRegex.pattern}."
        )
    }
}
val appVersionCodeRaw = versionProperty("VERSION_CODE")
val appVersionCode = appVersionCodeRaw
    .takeIf { positiveIntegerRegex.matches(it) }
    ?.toIntOrNull()
    ?: throw GradleException(
        "Repository-root version.properties has invalid VERSION_CODE '$appVersionCodeRaw'. " +
            "Expected an integer >= 1."
    )

data class ReleaseSigningConfig(
    val sourceDescription: String,
    val storeFile: File,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
)

// Release signing supports local repository-root keystore.properties (preferred)
// or CI environment variables (ANDROID_KEYSTORE_*).
val signingPropertiesText = providers.fileContents(
    rootProject.layout.projectDirectory.file("keystore.properties")
).asText.orNull

val releaseSigningConfig: ReleaseSigningConfig? = if (signingPropertiesText != null) {
    val signingProperties = Properties().apply {
        StringReader(signingPropertiesText).use(::load)
    }

    fun signingProperty(name: String): String = signingProperties.getProperty(name)
        ?.takeIf { it.isNotBlank() }
        ?: throw GradleException(
            "Repository-root keystore.properties is missing '$name'. " +
                "Copy keystore.properties.example to keystore.properties."
        )

    ReleaseSigningConfig(
        sourceDescription = "repository-root keystore.properties",
        // Relative keystore paths are resolved from the repository root.
        storeFile = rootProject.projectDir.resolve(signingProperty("storeFile")).normalize(),
        storePassword = signingProperty("storePassword"),
        keyAlias = signingProperty("keyAlias"),
        keyPassword = signingProperty("keyPassword"),
    )
} else {
    val envVarNames = listOf(
        "ANDROID_KEYSTORE_PATH",
        "ANDROID_KEYSTORE_PASSWORD",
        "ANDROID_KEY_ALIAS",
        "ANDROID_KEY_PASSWORD",
    )
    val envValues = envVarNames.associateWith { name ->
        providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }
    }
    if (envValues.values.any { it != null }) {
        val missingEnvVars = envValues.filterValues { it == null }.keys
        if (missingEnvVars.isNotEmpty()) {
            throw GradleException(
                "Incomplete CI release signing configuration. Missing or blank environment " +
                    "variable(s): ${missingEnvVars.joinToString(", ")}. " +
                    "Set all of ${envVarNames.joinToString(", ")}."
            )
        }
        ReleaseSigningConfig(
            sourceDescription = "ANDROID_KEYSTORE_* environment variables",
            // Relative keystore paths are resolved from the repository root; absolute paths stay as-is.
            storeFile = rootProject.projectDir
                .resolve(envValues.getValue("ANDROID_KEYSTORE_PATH")!!)
                .normalize(),
            storePassword = envValues.getValue("ANDROID_KEYSTORE_PASSWORD")!!,
            keyAlias = envValues.getValue("ANDROID_KEY_ALIAS")!!,
            keyPassword = envValues.getValue("ANDROID_KEY_PASSWORD")!!,
        )
    } else {
        null
    }
}

android {
    namespace = "moe.flinty.oamail"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "moe.flinty.oamail"
        minSdk = 24
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        releaseSigningConfig?.let { signing ->
            create("release") {
                storeFile = signing.storeFile
                storePassword = signing.storePassword
                keyAlias = signing.keyAlias
                keyPassword = signing.keyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseSigningConfig != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // Preserve the dependency notices shipped by both MIME4J artifacts.
            merges += "META-INF/DEPENDENCIES"
        }
    }

    sourceSets {
        getByName("androidTest") {
            assets.srcDir("src/test/resources")
        }
    }
}

gradle.taskGraph.whenReady {
    val requestsReleaseArtifact = allTasks.any { task ->
        task.path.startsWith(":app:") &&
            task.name.contains("Release") &&
            (task.name.startsWith("assemble") ||
                task.name.startsWith("bundle") ||
                task.name.startsWith("package"))
    }
    if (requestsReleaseArtifact) {
        val signing = releaseSigningConfig ?: throw GradleException(
            "Missing release signing configuration. For local builds, copy " +
                "keystore.properties.example to repository-root keystore.properties. " +
                "For CI builds, set ANDROID_KEYSTORE_PATH, ANDROID_KEYSTORE_PASSWORD, " +
                "ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD."
        )
        if (!signing.storeFile.isFile) {
            throw GradleException(
                "Release signing keystore file not found at " +
                    "'${signing.storeFile.absolutePath}' " +
                    "(configured via ${signing.sourceDescription})."
            )
        }
    }
}

dependencyLocking {
    lockAllConfigurations()
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.moshi)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.sqlcipher)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.mime4j.core)
    implementation(libs.mime4j.dom)
    implementation(libs.jsoup)
    coreLibraryDesugaring(libs.desugar)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.mockwebserver)
    androidTestImplementation(libs.okhttp.tls)
    androidTestImplementation(libs.bouncycastle.pkix)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.work.testing)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}
