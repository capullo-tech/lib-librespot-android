import com.google.protobuf.gradle.proto

plugins {
    id("com.android.library")
    id("maven-publish")
    id("com.google.protobuf")
}

android {
    namespace = "xyz.gianlu.librespot"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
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
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:${libs.versions.protobufJava.get()}"
    }
    generateProtoTasks {
        all().forEach { task ->
            task.builtins {
                create("java") {
                    option("lite")
                }
            }
        }
    }
}

dependencies {
    api(libs.protobuf.javalite)
    api("org.slf4j:slf4j-api:${libs.versions.slf4jHandroid.get()}")
    api(libs.slf4j.handroid)
    api("org.jetbrains:annotations:23.0.0")

    api("com.google.code.gson:gson:2.11.0")
    api("org.jcraft:jorbis:0.0.17")
    api("com.badlogicgames.jlayer:jlayer:1.0.2-gdx")
    api("com.squareup.okhttp3:okhttp:4.12.0")
}

publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "tech.capullo"
            artifactId = "librespot-android"
            version = "0.3.0"

            afterEvaluate {
                from(components["release"])
            }
        }
    }
}
