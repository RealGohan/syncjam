import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.gradle.api.artifacts.transform.InputArtifact
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformOutputs
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.artifacts.type.ArtifactTypeDefinition
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.syncjam.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.syncjam.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 18
        versionName = "1.5.5"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    androidResources {
        noCompress += "xpi"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.mozilla.geckoview:geckoview-arm64-v8a:133.0.20241209150345")
}

abstract class PassthroughArtifactTransform : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        outputs.file(inputArtifact)
    }
}

abstract class StripGeckoWebRtcAarTransform : TransformAction<TransformParameters.None> {
    @get:InputArtifact
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val inputArtifact: Provider<FileSystemLocation>

    override fun transform(outputs: TransformOutputs) {
        val inputFile = inputArtifact.get().asFile
        if (!inputFile.name.contains("geckoview", ignoreCase = true)) {
            outputs.file(inputArtifact)
            return
        }

        val outFile = outputs.file(inputFile.name)
        ZipFile(inputFile).use { srcZip ->
            ZipOutputStream(outFile.outputStream().buffered()).use { aarOut ->
                aarOut.setLevel(Deflater.BEST_SPEED)
                val entries = srcZip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    aarOut.putNextEntry(ZipEntry(entry.name))
                    if (entry.name == "classes.jar") {
                        val jarBytes = ByteArrayOutputStream()
                        ZipInputStream(srcZip.getInputStream(entry)).use { jarIn ->
                            ZipOutputStream(jarBytes).use { jarOut ->
                                jarOut.setLevel(Deflater.BEST_SPEED)
                                val buf = ByteArray(16384)
                                var ze = jarIn.nextEntry
                                while (ze != null) {
                                    val name = ze.name
                                    val keep = !name.startsWith("org/webrtc/") ||
                                        name == "org/webrtc/" ||
                                        name.startsWith("org/webrtc/videoengine/") ||
                                        name == "org/webrtc/Dav1dDecoder.class"
                                    if (keep) {
                                        jarOut.putNextEntry(ZipEntry(name))
                                        var n = jarIn.read(buf)
                                        while (n > 0) {
                                            jarOut.write(buf, 0, n)
                                            n = jarIn.read(buf)
                                        }
                                        jarOut.closeEntry()
                                    }
                                    ze = jarIn.nextEntry
                                }
                            }
                        }
                        aarOut.write(jarBytes.toByteArray())
                    } else if (!entry.isDirectory) {
                        srcZip.getInputStream(entry).use { it.copyTo(aarOut) }
                    }
                    aarOut.closeEntry()
                }
            }
        }
    }
}

val webrtcCleanAttr = Attribute.of("syncjam.webrtcClean", Boolean::class.javaObjectType)
dependencies.artifactTypes.maybeCreate("aar").attributes.attribute(webrtcCleanAttr, false)
dependencies.artifactTypes.maybeCreate("jar").attributes.attribute(webrtcCleanAttr, false)

dependencies.registerTransform(StripGeckoWebRtcAarTransform::class.java) {
    from.attribute(webrtcCleanAttr, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar")
    to.attribute(webrtcCleanAttr, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "aar")
}
dependencies.registerTransform(PassthroughArtifactTransform::class.java) {
    from.attribute(webrtcCleanAttr, false).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
    to.attribute(webrtcCleanAttr, true).attribute(ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE, "jar")
}

configurations.matching {
    it.name.endsWith("CompileClasspath") || it.name.endsWith("RuntimeClasspath")
}.configureEach {
    attributes.attribute(webrtcCleanAttr, true)
}
