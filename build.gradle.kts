// Top-level build file. DI is manual (see com.zerocache.guard.AppContainer in
// ZeroCacheApp.kt) by design: no kapt/ksp keeps CI builds fast and removes an
// entire class of Hilt/KSP-version-skew build failures.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
