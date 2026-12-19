// Copyright 2026 The azahar-touchscreen developers
// SPDX-License-Identifier: MIT

plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.20" apply false
    id("com.diffplug.spotless") version "7.0.2"
}

spotless {
    kotlin {
        target("app/src/**/*.kt")
        ktfmt("0.53").kotlinlangStyle()
    }
    kotlinGradle {
        target("*.gradle.kts", "app/*.gradle.kts")
        ktfmt("0.53").kotlinlangStyle()
    }
}
