plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "org.gamearchive.mobile"
    compileSdk = 36
    defaultConfig {
        applicationId = "org.gamearchive.mobile"
        minSdk = 30
        targetSdk = 34
        versionCode = 13
        versionName = "1.2.10"
        testInstrumentationRunner = "android.app.InstrumentationTestRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { resources.excludes += setOf("META-INF/DEPENDENCIES", "META-INF/LICENSE*", "META-INF/NOTICE*") }
}
dependencies {
    implementation("androidx.work:work-runtime:2.10.5")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("org.eclipse.jgit:org.eclipse.jgit:6.10.0.202406032230-r")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    implementation("org.slf4j:slf4j-nop:1.7.30")
    testImplementation("junit:junit:4.13.2")
}