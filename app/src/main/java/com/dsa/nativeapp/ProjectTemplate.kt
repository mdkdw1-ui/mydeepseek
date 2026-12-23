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
            // 앱 이름에 &, 따옴표 등이 있으면 XML/Kotlin 문자열이
            // 깨져 템플릿 빌드가 실패합니다. 파일 종류에 맞게 이스케이프합니다.
            val escapedName = when {
                path.endsWith(".xml") -> appName
                    .replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                    .replace("\"", "&quot;")
                path.endsWith(".kt") -> appName
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                    .replace("$", "\\" + '$')
                else -> appName
            }
            val filled = content
                .replace("__PACKAGE__", pkg)
                .replace("__APP_NAME__", escapedName)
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
            block("app/src/main/res/drawable/ic_launcher_foreground.xml", ICON_FOREGROUND),
            block("app/src/main/res/drawable/ic_launcher_background.xml", ICON_BACKGROUND),
            block("app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml", ICON_ADAPTIVE),
            block("app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml", ICON_ADAPTIVE),
            block(".github/workflows/android.yml", WORKFLOW)
        )
    }

    /**
     * 기존 저장소에 빌드 자동화가 없을 때 자동으로 채워 넣는 파일들.
     * 워크플로가 있어야 push할 때마다 Actions 빌드가 돕니다.
     */
    fun scaffoldFiles(repoName: String): List<FileBlockParser.FileBlock> {
        fun block(path: String, content: String): FileBlockParser.FileBlock {
            return FileBlockParser.FileBlock(
                path,
                content.replace("__REPO_NAME__", repoName)
            )
        }
        return listOf(
            block("settings.gradle.kts", SETTINGS_GRADLE),
            block("build.gradle.kts", ROOT_BUILD_GRADLE),
            block("gradle.properties", GRADLE_PROPERTIES),
            block(".gitignore", GITIGNORE),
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
        *.p12
        *.keystore
        release.keystore
    """.trimIndent() + "\n"

    private val APP_BUILD_GRADLE = """
        plugins {
            id("com.android.application")
            id("org.jetbrains.kotlin.android")
        }

        // 고정 서명 키: GitHub Secrets(KEYSTORE_BASE64 등)가 있으면 그 키로 서명해
        // 덮어쓰기 업데이트가 가능하게 하고, 없으면 워크플로가 빌드를 중단합니다(서명 불일치 방지).
        // 버전은 0.01씩 올립니다 (1.00 -> 1.01 ...), versionCode도 함께 1씩 올립니다.
        val ksFile = file(System.getenv("KEYSTORE_PATH") ?: "release.keystore")
        val ksPassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
        val ksAlias = System.getenv("KEY_ALIAS") ?: ""
        val ksKeyPassword = System.getenv("KEY_PASSWORD") ?: ""
        val hasKeystore = ksFile.exists()

        android {
            namespace = "__PACKAGE__"
            compileSdk = 35

            defaultConfig {
                applicationId = "__PACKAGE__"
                minSdk = 26
                targetSdk = 35
                versionCode = 100
                versionName = "1.00"
            }

            signingConfigs {
                if (hasKeystore) {
                    create("release") {
                        storeFile = ksFile
                        storePassword = ksPassword
                        storeType = "PKCS12"
                        keyAlias = ksAlias
                        keyPassword = ksKeyPassword
                    }
                }
            }

            buildTypes {
                debug {
                    if (hasKeystore) {
                        signingConfig = signingConfigs.getByName("release")
                    }
                }
                release {
                    if (hasKeystore) {
                        signingConfig = signingConfigs.getByName("release")
                    }
                }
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
                android:icon="@mipmap/ic_launcher"
                android:roundIcon="@mipmap/ic_launcher_round"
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
        import android.view.View
        import android.widget.TextView
        import androidx.appcompat.app.AppCompatActivity
        import androidx.core.view.ViewCompat
        import androidx.core.view.WindowInsetsCompat

        class MainActivity : AppCompatActivity() {

            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                setContentView(R.layout.activity_main)

                // 상태바/내비게이션 바/키보드와 겹치지 않게 시스템 여백 적용
                val root = findViewById<View>(R.id.rootLayout)
                val basePadding = (24 * resources.displayMetrics.density).toInt()
                ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
                    val bars = insets.getInsets(
                        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
                    )
                    view.setPadding(
                        basePadding + bars.left,
                        basePadding + bars.top,
                        basePadding + bars.right,
                        basePadding + bars.bottom
                    )
                    insets
                }

                val title = findViewById<TextView>(R.id.titleText)
                title.text = "__APP_NAME__"
            }
        }
    """.trimIndent() + "\n"

    private val ACTIVITY_MAIN = """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:id="@+id/rootLayout"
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
          workflow_dispatch:

        concurrency:
          group: build-${'$'}{{ github.ref }}
          cancel-in-progress: true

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

              - name: Decode signing keystore
                env:
                  KEYSTORE_BASE64: ${'$'}{{ secrets.KEYSTORE_BASE64 }}
                run: |
                  if [ -n "${'$'}KEYSTORE_BASE64" ]; then
                    echo "${'$'}KEYSTORE_BASE64" | base64 -d > app/release.keystore
                    echo "keystore decoded"
                  else
                    echo "::error::고정 서명 Secrets(KEYSTORE_BASE64 등)가 없습니다. 디버그 서명으로 빌드하면 나중에 서명 불일치가 되므로 빌드를 중단합니다. Secrets 등록 후 다시 실행하세요."
                    exit 1
                  fi

              - name: Build debug APK
                env:
                  KEYSTORE_PATH: release.keystore
                  KEYSTORE_PASSWORD: ${'$'}{{ secrets.KEYSTORE_PASSWORD }}
                  KEY_ALIAS: ${'$'}{{ secrets.KEY_ALIAS }}
                  KEY_PASSWORD: ${'$'}{{ secrets.KEY_PASSWORD }}
                run: gradle assembleDebug --stacktrace

              - name: Upload APK
                uses: actions/upload-artifact@v4
                with:
                  name: __REPO_NAME__-debug
                  path: app/build/outputs/apk/debug/app-debug.apk
    """.trimIndent() + "\n"

    private val ICON_FOREGROUND = """
        <?xml version="1.0" encoding="utf-8"?>
        <vector xmlns:android="http://schemas.android.com/apk/res/android"
            android:width="108dp"
            android:height="108dp"
            android:viewportWidth="108"
            android:viewportHeight="108">
            <path
                android:pathData="M38,38 L26,54 L38,70"
                android:strokeColor="#FFFFFF"
                android:strokeWidth="6.5"
                android:strokeLineCap="round"
                android:strokeLineJoin="round"
                android:fillColor="#00000000" />
            <path
                android:pathData="M70,38 L82,54 L70,70"
                android:strokeColor="#FFFFFF"
                android:strokeWidth="6.5"
                android:strokeLineCap="round"
                android:strokeLineJoin="round"
                android:fillColor="#00000000" />
            <path
                android:pathData="M59,33 L49,75"
                android:strokeColor="#38BDF8"
                android:strokeWidth="6.5"
                android:strokeLineCap="round"
                android:strokeLineJoin="round"
                android:fillColor="#00000000" />
        </vector>
    """.trimIndent() + "\n"

    private val ICON_BACKGROUND = """
        <?xml version="1.0" encoding="utf-8"?>
        <shape xmlns:android="http://schemas.android.com/apk/res/android"
            android:shape="rectangle">
            <gradient
                android:angle="270"
                android:startColor="#1450A0"
                android:endColor="#0B1F3A"
                android:type="linear" />
        </shape>
    """.trimIndent() + "\n"

    private val ICON_ADAPTIVE = """
        <?xml version="1.0" encoding="utf-8"?>
        <adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
            <background android:drawable="@drawable/ic_launcher_background" />
            <foreground android:drawable="@drawable/ic_launcher_foreground" />
        </adaptive-icon>
    """.trimIndent() + "\n"
}
