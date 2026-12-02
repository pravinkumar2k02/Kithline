plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.kithline.designsystem"
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":core-engine"))
    api(platform(libs.compose.bom))
    api(libs.compose.ui)
    api(libs.compose.foundation)
    api(libs.compose.material3)
    api(libs.compose.icons.extended)
    api(libs.core.ktx)
    api(libs.activity.compose)
    api(libs.lifecycle.runtime.compose)
    implementation(libs.zxing.core)
    implementation(libs.zxing.embedded)
}
