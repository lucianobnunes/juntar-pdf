plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Número da versão vem do GitHub Actions (cada publicação = versão nova).
val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val keystoreDir = rootProject.file("keystore")
val keystorePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: ""

android {
    namespace = "br.com.nucleodador.juntarpdf"
    compileSdk = 34

    defaultConfig {
        applicationId = "br.com.nucleodador.juntarpdf"
        minSdk = 28
        targetSdk = 34
        versionCode = buildNumber
        versionName = "1.$buildNumber"
        buildConfigField("String", "UPDATE_URL", "\"https://pdf.nunesapp.com.br/\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // Mesma chave sempre: permite atualizar por cima sem desinstalar.
    signingConfigs {
        create("fixa") {
            storeFile = File(keystoreDir, "juntarpdf.jks")
            storePassword = keystorePassword
            keyAlias = "juntarpdf"
            keyPassword = keystorePassword
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixa")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("fixa")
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
}
