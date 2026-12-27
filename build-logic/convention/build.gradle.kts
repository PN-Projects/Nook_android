plugins {
    `kotlin-dsl`
}

group = "nook.buildlogic"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    compileOnly(libs.android.gradlePlugin)
    compileOnly(libs.kotlin.gradlePlugin)
    compileOnly(libs.compose.gradlePlugin)
    compileOnly(libs.ksp.gradlePlugin)
    compileOnly(libs.detekt.gradlePlugin)
}

gradlePlugin {
    plugins {
        register("androidApplication") {
            id = "nook.android.application"
            implementationClass = "nook.buildlogic.AndroidApplicationConventionPlugin"
        }
        register("androidLibrary") {
            id = "nook.android.library"
            implementationClass = "nook.buildlogic.AndroidLibraryConventionPlugin"
        }
        register("androidCompose") {
            id = "nook.android.compose"
            implementationClass = "nook.buildlogic.AndroidComposeConventionPlugin"
        }
        register("androidHilt") {
            id = "nook.android.hilt"
            implementationClass = "nook.buildlogic.AndroidHiltConventionPlugin"
        }
        register("androidFeature") {
            id = "nook.android.feature"
            implementationClass = "nook.buildlogic.AndroidFeatureConventionPlugin"
        }
        register("root") {
            id = "nook.root"
            implementationClass = "nook.buildlogic.RootConventionPlugin"
        }
        register("androidBaselineProfile") {
            id = "nook.android.baselineprofile"
            implementationClass = "nook.buildlogic.AndroidBaselineProfileConventionPlugin"
        }
        register("jvmLibrary") {
            id = "nook.jvm.library"
            implementationClass = "nook.buildlogic.JvmLibraryConventionPlugin"
        }
    }
}
