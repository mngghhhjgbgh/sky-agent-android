pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
    // v1.1.5: litertlm-android 0.21.0 클래스가 Java 25(class file major 69) 바이트코드라
    // AGP 내장 R8 로는 dexing 이 실패한다("Unsupported class file major version 69").
    // R8 8.13.25(V25/class 69 지원)로 덮어써서 dexing 하도록 한다.
    buildscript {
        repositories {
            google()
            mavenCentral()
            maven { url = uri("https://storage.googleapis.com/r8-releases/raw") }
        }
        dependencies {
            classpath("com.android.tools:r8:8.13.25")
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "SkyAgent"
include(":app")
