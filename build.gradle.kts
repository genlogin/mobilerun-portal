// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.jetbrains.kotlin.android) apply false
    // Python nhúng cho bộ chạy kịch bản RunDroid trên máy (app/src/main/python, runner/RunnerManager.kt)
    id("com.chaquo.python") version "17.2.0" apply false
}