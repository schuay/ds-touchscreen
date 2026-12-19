// Copyright 2026 The ds-touchscreen developers
// SPDX-License-Identifier: MIT

import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun signingProp(name: String): String? =
    providers
        .gradleProperty(name)
        .orElse(providers.environmentVariable(name))
        .orNull
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

android {
    namespace = "cx.linke.dstouchscreen"
    compileSdk = 35

    val resolvedVersionCode =
        providers
            .gradleProperty("buildNumber")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { raw ->
                val code = raw.toIntOrNull()
                require(code != null && code > 0) {
                    "buildNumber must be a positive Int, got: $raw"
                }
                code
            } ?: 1

    defaultConfig {
        applicationId = "cx.linke.dstouchscreen"
        minSdk = 29
        targetSdk = 35
        versionCode = resolvedVersionCode
        versionName = "1.0.0"
    }

    val keystorePath = signingProp("SIGNING_KEYSTORE")
    val keyAliasName = signingProp("SIGNING_KEY_ALIAS")
    val passwordFilePath = signingProp("SIGNING_PASSWORD_FILE")
    val hasReleaseSigning = keystorePath != null && keyAliasName != null && passwordFilePath != null

    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                val passwordFile = File(passwordFilePath!!)
                require(passwordFile.isFile) {
                    "SIGNING_PASSWORD_FILE does not exist: $passwordFilePath"
                }
                val password = passwordFile.readText().trim()
                storeFile = File(keystorePath!!)
                storePassword = password
                keyAlias = keyAliasName
                keyPassword = password
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig =
                signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions { jvmTarget = "17" }

    lint { abortOnError = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
