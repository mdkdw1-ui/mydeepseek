package com.dsa.nativeapp

/**
 * 새 안드로이드 앱 프로젝트의 기본 파일 묶음.
 * 이 템플릿만으로 GitHub Actions 빌드가 성공하는 최소 구성이며,
 * 이후 DeepSeek가 생성한 파일로 교체/확장합니다.
 */
object ProjectTemplate {

    fun sanitizeRepoName(name: String): String {
        return name.trim().lowercase()
            .replace(Regex("[^a-z0-9._-]"), "-")
            .replace(Regex("-+"), "-")
            .trim('-', '.', '_')
    }

    fun packageNameFor(repoName: String): String {
        val cleaned = repoName.lowercase().replace(Regex("[^a-z0-9]"), "")
        val suffix = if (cleaned.isBlank() || cleaned.first().isDigit()) "app$cleaned" else cleaned
        return "com.dsa.$suffix"
    }

    fun files(appName: String, repoName: String): List<FileBlockParser.FileBlock> {
        val pkg = packageNameFor(repoName)
        val pkgPath = pkg.replace('.', '/')

        fun block(path: String, content: String): FileBlockParser.FileBlock {
            val filled = content
                .replace("__PACKAGE__", pkg)
                .replace("__APP_NAME__", appName)
                .replace("__REPO_NAME__", repoName)
            return FileBlockParser.FileBlock(path, filled)
        }

        return listOf(
            block("settings.gradle.kts", SETTINGS_GRADLE),
            block("build.gradle.kts", ROOT_BUILD_GRADLE),
            block("gradle.properties", GRADLE_PROPERTIES),
            block(".gitignore", GITIGNORE),
            block("app/build.gradle.kts", APP_BUILD_GRADLE),
            block("app/src/main/AndroidManifest.xml", MANIFEST),
            block("app/src/main/java/$pkgPath/MainActivity.kt", MAIN_ACTIVITY),
            block("app/src/main/res/layout/activity_main.xml", ACTIVITY_MAIN),
            block("app/src/main/res/values/themes.xml", THEMES),
            block(".github/workflows/android.yml", WORKFLOW)
        )
    }

    private val SETTINGS_GRADLE = """
        pluginManagement {
            repositories {
                google()
                mavenCentral()
                gradlePluginPortal()
            }
        }

        dependencyResolutionManagement {
            repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
            repositories {
                google()
                mavenCentral()
            }
        }

        rootProject.name = "__REPO_NAME__"
        include(":app")
    """.trimIndent() + "\n"

    private val ROOT_BUILD_GRADLE = """
        plugins {
            id("com.android.application") version "8.7.3" apply false
            id("org.jetbrains.kotlin.android") version "2.0.21" apply false
        }
    """.trimIndent() + "\n"

    private val GRADLE_PROPERTIES = """
        org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8
        android.useAndroidX=true
        kotlin.code.style=official
        android.nonTransitiveRClass=true
    """.trimIndent() + "\n"

    private val GITIGNORE = """
        *.iml
        .gradle
        /local.properties
        /.idea
        .DS_Store
        /build
        /captures
        .externalNativeBuild
        .cxx
        local.properties
    """.trimIndent() + "\n"

    private val APP_BUILD_GRADLE = """
        plugins {
            id("com.android.application")
            id("org.jetbrains.kotlin.android")
        }

        android {
            namespace = "__PACKAGE__"
            compileSdk = 35

            defaultConfig {
                applicationId = "__PACKAGE__"
                minSdk = 26
                targetSdk = 35
                versionCode = 1
                versionName = "1.0"
            }

            buildFeatures {
                viewBinding = true
            }

            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }

            kotlinOptions {
                jvmTarget = "17"
            }
        }

        dependencies {
            implementation("androidx.core:core-ktx:1.13.1")
            implementation("androidx.appcompat:appcompat:1.7.0")
            implementation("com.google.android.material:material:1.12.0")
        }
    """.trimIndent() + "\n"

    private val MANIFEST = """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">

            <uses-permission android:name="android.permission.INTERNET" />

            <application
                android:allowBackup="true"
                android:label="__APP_NAME__"
                android:supportsRtl="true"
                android:theme="@style/Theme.App">

                <activity
                    android:name=".MainActivity"
                    android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>
        </manifest>
    """.trimIndent() + "\n"

    private val MAIN_ACTIVITY = """
        package __PACKAGE__

        import android.os.Bundle
        import android.widget.TextView
        import androidx.appcompat.app.AppCompatActivity

        class MainActivity : AppCompatActivity() {

            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                setContentView(R.layout.activity_main)

                val title = findViewById<TextView>(R.id.titleText)
                title.text = "__APP_NAME__"
            }
        }
    """.trimIndent() + "\n"

    private val ACTIVITY_MAIN = """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="match_parent"
            android:gravity="center"
            android:orientation="vertical"
            android:padding="24dp">

            <TextView
                android:id="@+id/titleText"
                android:layout_width="wrap_content"
                android:layout_height="wrap_content"
                android:text="__APP_NAME__"
                android:textAppearance="?attr/textAppearanceHeadlineMedium" />
        </LinearLayout>
    """.trimIndent() + "\n"

    private val THEMES = """
        <?xml version="1.0" encoding="utf-8"?>
        <resources>
            <style name="Theme.App" parent="Theme.Material3.DayNight.NoActionBar" />
        </resources>
    """.trimIndent() + "\n"

    private val WORKFLOW = """
        name: Build Android APK

        on:
          push:
            branches: [ main, master ]
          workflow_dispatch:

        jobs:
          build:
            runs-on: ubuntu-latest
            steps:
              - name: Checkout
                uses: actions/checkout@v4

              - name: Set up Java
                uses: actions/setup-java@v4
                with:
                  distribution: temurin
                  java-version: '17'

              - name: Set up Gradle
                uses: gradle/actions/setup-gradle@v4
                with:
                  gradle-version: '8.10.2'

              - name: Build debug APK
                run: gradle assembleDebug --stacktrace

              - name: Upload APK
                uses: actions/upload-artifact@v4
                with:
                  name: __REPO_NAME__-debug
                  path: app/build/outputs/apk/debug/app-debug.apk
    """.trimIndent() + "\n"
}
