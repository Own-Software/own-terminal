import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.roborazzi)
}

// Developer/owner settings live in android/local.properties (gitignored). See local.properties.example.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}

fun prop(name: String, default: String = ""): String = localProps.getProperty(name, default).trim()

fun quoted(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// Release builds talk to the deployed backend and are signed with a keystore kept OUTSIDE the repo.
// The keystore password is never stored: android/release.sh asks for it and passes it to this one
// Gradle run in OWN_TERMINAL_KEYSTORE_PASSWORD (PKCS12: the key uses the same password).
// Release target: "test" (default, release.* properties) or "live" (release.live.* properties, real money).
// Chosen with android/release.sh test|live, which passes -Pownterminal.target.
val releaseTarget = providers.gradleProperty("ownterminal.target").orNull ?: "test"
val isLiveRelease = releaseTarget == "live"
val releaseBackendUrl = if (isLiveRelease) prop("release.live.backend.url") else prop("release.backend.url")
// Phone sign-in (docs/dev-setup.md "Phone sign-in"): the target's Workload Identity provider (canonical name), its
// issuer URI and the invoker service account. Not secret. Debug builds use the test pool (auth.* properties).
val releaseAuthPrefix = if (isLiveRelease) "release.live.auth." else "release.auth."
val releaseAuthProvider = prop(releaseAuthPrefix + "provider")
val releaseAuthInvokerSa = prop(releaseAuthPrefix + "invokerSa")
val releaseAuthIssuer = prop(releaseAuthPrefix + "issuer")
val debugBackendUrl = prop("backend.url", "http://127.0.0.1:8080")
val debugAuthProvider = prop("auth.provider")
val debugAuthInvokerSa = prop("auth.invokerSa")
// The ID token's audience. Release: always the backend URL. Debug: the test service's URL, also while backend.url is
// the laptop (adb reverse); the local backend then checks that same audience (device-test skill, run_backend.sh).
val debugAuthAudience = prop("auth.audience", debugBackendUrl)
val releaseLocationId =
    if (isLiveRelease) prop("release.live.stripe.locationId") else prop("release.stripe.locationId", prop("stripe.locationId"))
val releaseStoreFile = prop("release.storeFile")
val releaseKeyAlias = prop("release.keyAlias", "ownterminal")
val keystorePassword: String = providers.environmentVariable("OWN_TERMINAL_KEYSTORE_PASSWORD").orNull.orEmpty()

android {
    namespace = "uk.ownterminal.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "uk.ownterminal.app"
        minSdk = 26 // Stripe Terminal SDK 6.0.0 minimum
        targetSdk = 36
        versionCode = 3
        versionName = "0.3.0"

        buildConfigField("String", "BACKEND_URL", quoted(debugBackendUrl))
        buildConfigField("String", "STRIPE_LOCATION_ID", quoted(prop("stripe.locationId")))
        buildConfigField("long", "MAX_AMOUNT_PENCE", "${prop("charge.maxPence", "100000").toLong()}L")
        buildConfigField("String", "BUSINESS_DESCRIPTION", quoted(prop("charge.description", "Card payment")))
    }

    signingConfigs {
        if (releaseStoreFile.isNotEmpty() && keystorePassword.isNotEmpty()) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = keystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = keystorePassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("boolean", "USE_SIMULATED_READER", prop("reader.simulated", "true"))
            // Which device key and enrol file this build uses (auth/DeviceKey): the debug app's own key, enrolled
            // in the test pool only (infra/mode.sh enrol test --debug).
            buildConfigField("String", "AUTH_TARGET", quoted("debug"))
            buildConfigField("String", "AUTH_PROVIDER", quoted(debugAuthProvider))
            buildConfigField("String", "AUTH_INVOKER_SA", quoted(debugAuthInvokerSa))
            buildConfigField("String", "AUTH_ISSUER", quoted(prop("auth.issuer")))
            buildConfigField("String", "AUTH_AUDIENCE", quoted(debugAuthAudience))
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // The physical WisePad 3 is always used in release builds.
            buildConfigField("boolean", "USE_SIMULATED_READER", "false")
            buildConfigField("String", "BACKEND_URL", quoted(releaseBackendUrl))
            buildConfigField("String", "STRIPE_LOCATION_ID", quoted(releaseLocationId))
            buildConfigField("String", "AUTH_TARGET", quoted(releaseTarget))
            buildConfigField("String", "AUTH_PROVIDER", quoted(releaseAuthProvider))
            buildConfigField("String", "AUTH_INVOKER_SA", quoted(releaseAuthInvokerSa))
            buildConfigField("String", "AUTH_ISSUER", quoted(releaseAuthIssuer))
            buildConfigField("String", "AUTH_AUDIENCE", quoted(releaseBackendUrl))
            versionNameSuffix = if (isLiveRelease) "-live" else "-test"
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true // Robolectric (screenshot tests)
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.stripe.terminal)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)

    // Screenshot tests (ScreensTest): every screen drawn on the JVM and compared with src/test/screenshots/.
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.androidx.test.junit)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

roborazzi {
    outputDir.set(file("src/test/screenshots"))
}

// //iam.googleapis.com/projects/<number>/locations/global/workloadIdentityPools/<pool>/providers/<provider>
val providerName =
    Regex("^//iam\\.googleapis\\.com/projects/[0-9]+/locations/global/workloadIdentityPools/[a-z0-9-]{4,32}/providers/[a-z0-9-]{4,32}$")

// The debug app's key is enrolled in the test pool only (infra/mode.sh enrol test --debug): refuse live settings.
// Empty auth.* still builds; the app then says "This phone isn't set up for payments yet".
val debugProblems = buildList {
    if (debugAuthProvider.contains("-live-") || debugAuthInvokerSa.contains("-live-")) add("auth.* must name the TEST pool and invoker, never live")
    if (debugAuthAudience.contains("-live") || debugBackendUrl.contains("-live")) add("debug builds must not use a live backend URL")
    if (debugAuthProvider.isNotEmpty() && !providerName.matches(debugAuthProvider)) {
        add("auth.provider must be the provider's canonical name (//iam.googleapis.com/projects/<number>/...)")
    }
}
tasks.matching { it.name == "preDebugBuild" }.configureEach {
    val problems = debugProblems
    doFirst {
        if (problems.isNotEmpty()) throw GradleException("Debug build misconfigured in local.properties:\n - " + problems.joinToString("\n - "))
    }
}

// Refuse to produce a release APK that is unsigned or points anywhere but an HTTPS backend.
val releaseProblems = buildList {
    if (releaseTarget != "test" && releaseTarget != "live") add("ownterminal.target must be test or live, not $releaseTarget")
    if (!releaseBackendUrl.startsWith("https://")) add("the $releaseTarget backend URL must be an https:// URL")
    // A live build may only talk to the live service, and a test build never to it.
    if (isLiveRelease && !releaseBackendUrl.contains("-live")) add("live build must use the live backend URL (<SERVICE_PREFIX>live in infra/ownterminal.conf)")
    if (!isLiveRelease && releaseBackendUrl.contains("-live")) add("test build must not use a live backend URL")
    // Phone sign-in: the target's own pool and invoker, so a test build can never sign in to live and vice versa.
    if (!providerName.matches(releaseAuthProvider)) {
        add("${releaseAuthPrefix}provider must be the provider's canonical name (//iam.googleapis.com/projects/<number>/...)")
    }
    if (isLiveRelease != releaseAuthProvider.contains("-live-devices")) add("${releaseAuthPrefix}provider must be the $releaseTarget pool's")
    if (!releaseAuthInvokerSa.endsWith(".iam.gserviceaccount.com")) add("${releaseAuthPrefix}invokerSa must be a service account email")
    if (isLiveRelease != releaseAuthInvokerSa.contains("-live-")) add("${releaseAuthPrefix}invokerSa must be the $releaseTarget invoker")
    if (!releaseAuthIssuer.startsWith("https://")) add("${releaseAuthPrefix}issuer must be an https:// URI")
    if (!releaseLocationId.startsWith("tml_")) add("the $releaseTarget Stripe Location id is missing")
    if (releaseStoreFile.isEmpty() || !file(releaseStoreFile).isFile) add("release.storeFile must point at the keystore (outside the repo)")
    if (keystorePassword.isEmpty()) add("no keystore password: build releases with android/release.sh, which asks for it")
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    val problems = releaseProblems
    doFirst {
        if (problems.isNotEmpty()) throw GradleException("Release build not configured in local.properties:\n - " + problems.joinToString("\n - "))
    }
}
