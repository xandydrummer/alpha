plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.xandydrummer.camerapro"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.xandydrummer.camerapro"
        minSdk = 26
        targetSdk = 34
        // Cada compilação recebe um número maior; ele aparece na tela do app.
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "2.0"

        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_static" } }
    }

    // Usa o NDK que já vem instalado na máquina do GitHub, em vez de baixar outro.
    System.getenv("ANDROID_NDK_ROOT")?.let { ndkVersion = File(it).name }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }

    signingConfigs {
        // Chave fixa de TESTE: permite instalar uma versão por cima da outra.
        // Para publicar em loja é preciso criar outra chave, guardada fora do repositório.
        create("teste") {
            storeFile = file("teste.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("teste")
        }
        debug {
            signingConfig = signingConfigs.getByName("teste")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
