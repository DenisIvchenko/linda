import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.gradle.api.GradleException

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.skycatslab.angelika"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.skycatslab.lindaai"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// First build only: obtain the official Russian Vosk model for packaging into
// the APK. No network access is needed by the installed application.
// The checked model is Apache-2.0 licensed, independent of any activation server.
val modelArchiveName = "vosk-model-small-ru-0.22.zip"
val modelSha256 = "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"
val modelPath = layout.projectDirectory.dir("src/main/assets/model-ru").asFile
val modelUuid = File(modelPath, "uuid")

val prepareRussianVoskModel by tasks.registering {
    group = "vosk"
    description = "Download and unpack the offline Vosk Russian model once"
    outputs.file(modelUuid)
    inputs.property("sha256", modelSha256)

    doLast {
        // If a previously extracted model is present, keep it on future builds.
        if (modelUuid.isFile && File(modelPath, "am/final.mdl").isFile) {
            return@doLast
        }

        val archive = layout.buildDirectory.file("vosk-download/$modelArchiveName").get().asFile
        archive.parentFile.mkdirs()

        fun digestSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { byte ->
                (byte.toInt() and 0xff).toString(16).padStart(2, '0')
            }
        }

        if (!archive.isFile || digestSha256(archive) != modelSha256) {
            // Official source, with an independently mirrored copy as fallback.
            val urls = listOf(
                "https://alphacephei.com/vosk/models/$modelArchiveName",
                "https://huggingface.co/rhasspy/vosk-models/resolve/main/ru/$modelArchiveName"
            )
            var lastError: Exception? = null
            var successful = false
            urls.forEach { address ->
                if (!successful) {
                    try {
                        println("Vosk: downloading model (first build only) from $address")
                        val connection = URL(address).openConnection()
                        connection.connectTimeout = 20_000
                        connection.readTimeout = 120_000
                        connection.getInputStream().use { input ->
                            archive.outputStream().use { output -> input.copyTo(output) }
                        }
                        if (digestSha256(archive) != modelSha256) {
                            throw GradleException("Model SHA-256 differs from the official archive")
                        }
                        successful = true
                    } catch (error: Exception) {
                        lastError = error
                        archive.delete()
                        println("Vosk download failed: ${error.message}")
                    }
                }
            }
            if (!successful) {
                throw GradleException(
                    "Could not fetch the Russian Vosk model. Check internet access. " +
                        "Alternatively put the official $modelArchiveName archive in " +
                        "app/build/vosk-download/ and press Run again.",
                    lastError
                )
            }
        }

        val prefix = "vosk-model-small-ru-0.22/"
        modelPath.deleteRecursively()
        modelPath.mkdirs()
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (!entry.name.startsWith(prefix)) continue
                val relativeName = entry.name.removePrefix(prefix)
                if (relativeName.isBlank()) continue
                val output = File(modelPath, relativeName)
                if (!output.canonicalPath.startsWith(modelPath.canonicalPath + File.separator)) {
                    throw GradleException("Invalid ZIP path in Vosk model")
                }
                if (entry.isDirectory) {
                    output.mkdirs()
                } else {
                    output.parentFile.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        output.outputStream().use { stream -> input.copyTo(stream) }
                    }
                }
            }
        }
        if (!File(modelPath, "am/final.mdl").isFile) {
            throw GradleException("Vosk model archive has no am/final.mdl")
        }
        modelUuid.writeText("vosk-small-ru-0.22-full-vocab-v1\n")
        println("Vosk: model extracted successfully to $modelPath")
    }
}

// Make sure assets are populated before Android Gradle Plugin packages them.
tasks.matching { it.name == "preBuild" || (it.name.startsWith("merge") && it.name.endsWith("Assets")) }
    .configureEach {
        dependsOn(prepareRussianVoskModel)
    }

