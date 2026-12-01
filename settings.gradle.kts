rootProject.name = "rx"

pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

include(":rx-protocol", ":rx-defs", ":rx-session", ":rx-app")
if (!providers.gradleProperty("rx.iosOnly").isPresent) include(":app")

include(":xb-tune", ":xb-link", ":xb-crypto", ":xb-container")
// 匯入 XTune 安裝檔（金鑰、定義檔）、官方原廠檔、在手機上做調校包：xb-container
