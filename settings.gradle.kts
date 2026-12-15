pluginManagement {
    repositories {
        if (providers.gradleProperty("mirror").orNull == "cn") {
            maven("https://repo.huaweicloud.com/repository/maven/")
            maven("https://maven.aliyun.com/repository/google")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (providers.gradleProperty("mirror").orNull == "cn") {
            maven("https://repo.huaweicloud.com/repository/maven/")
            maven("https://maven.aliyun.com/repository/google")
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "TeleSIP"
include(":app", ":core", ":engine-api", ":engine-baresip", ":platform", ":telecom")
include(":tests:pbx")
