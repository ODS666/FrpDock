// FrpDock 根构建脚本。
// 版本策略见 docs/design/06-build-test-release.md §2：跟随最低可行版本，不追新。
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
