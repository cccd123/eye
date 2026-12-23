// FastBle（Apache-2.0）源码，原样取自调试 App 的 FastBleLib 模块，
// 其中 writeNoSplit / getEffectiveMtu 是调试阶段加入并已真机验证的改动。
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.clj.fastble"
    compileSdk = 35

    defaultConfig {
        minSdk = 29
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
