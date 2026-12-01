buildscript {
    repositories {
        google()
        mavenCentral()
    }
    dependencies {
        classpath("com.android.tools.build:gradle:8.7.3")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21")
        classpath("org.jetbrains.kotlin:compose-compiler-gradle-plugin:2.0.21")
        classpath("org.jetbrains.kotlin:kotlin-serialization:2.0.21")
    }
}

apply(plugin = "com.android.application")
apply(plugin = "org.jetbrains.kotlin.android")
apply(plugin = "org.jetbrains.kotlin.plugin.compose")
apply(plugin = "org.jetbrains.kotlin.plugin.serialization")

repositories {
    google()
    mavenCentral()
}

configure<com.android.build.gradle.AppExtension> {
    namespace = "com.ur.reader"
    compileSdkVersion(34)

    defaultConfig {
        applicationId = "com.ur.reader"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    val customKeystore = file("${System.getProperty("user.home")}/.config/ur/ur-release.jks")
    if (customKeystore.exists()) {
        signingConfigs {
            create("urKey") {
                storeFile = customKeystore
                storePassword = (project.findProperty("UR_KEYSTORE_PASS") as? String ?: "")
                keyAlias = "ur-key"
                keyPassword = (project.findProperty("UR_KEYSTORE_PASS") as? String ?: "")
            }
        }
        buildTypes {
            getByName("debug") {
                signingConfig = signingConfigs.getByName("urKey")
            }
            getByName("release") {
                isMinifyEnabled = false
                signingConfig = signingConfigs.getByName("urKey")
            }
        }
    }

    buildFeatures.compose = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    add("implementation", "androidx.core:core-ktx:1.13.1")
    add("implementation", "androidx.activity:activity-compose:1.9.3")
    add("implementation", platform("androidx.compose:compose-bom:2024.10.01"))
    add("implementation", "androidx.compose.ui:ui")
    add("implementation", "androidx.compose.material3:material3")
    add("implementation", "com.squareup.okhttp3:okhttp:4.12.0")
    add("implementation", "org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    add("implementation", "net.dankito.readability4j:readability4j:1.0.8")
}
