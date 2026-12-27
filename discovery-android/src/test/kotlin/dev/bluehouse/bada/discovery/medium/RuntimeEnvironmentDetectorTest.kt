/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.discovery.medium

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class RuntimeEnvironmentDetectorTest {
    @Test
    fun `detects HarmonyOS NEXT iSulad cgroup container`() {
        val detected =
            RuntimeEnvironmentDetector.isCompatibilityContainer(
                cgroupTextProvider = { "12:pids:/isulad/9f8c7a6b\n0::/isulad/9f8c7a6b" },
                propertyReader = { null },
                buildFields = listOf("HUAWEI/ALN-AL00/HWALN:12"),
            )

        assertThat(detected).isTrue()
    }

    @Test
    fun `detects DroiTong or EasyAbroad system properties`() {
        val detected =
            RuntimeEnvironmentDetector.isCompatibilityContainer(
                cgroupTextProvider = { "0::/uid_10234/pid_4321" },
                propertyReader = { key ->
                    if (key == "ro.product.system.model") "ZhuoyiContainer" else null
                },
                buildFields = emptyList(),
            )

        assertThat(detected).isTrue()
    }

    @Test
    fun `does not treat bare-metal Android or AOSP HarmonyOS 4 cgroups as container`() {
        val detected =
            RuntimeEnvironmentDetector.isCompatibilityContainer(
                cgroupTextProvider = { "11:cpuacct:/uid_10188\n0::/uid_10188/pid_12093" },
                propertyReader = { key ->
                    when (key) {
                        "ro.boot.container" -> "0"
                        "ro.product.system.model" -> "ALN-AL00"
                        else -> null
                    }
                },
                buildFields = listOf("HUAWEI/ALN-AL00/HWALN:12/HUAWEIALN-AL00:user/release-keys"),
            )

        assertThat(detected).isFalse()
    }
}
