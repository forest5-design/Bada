/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.discovery.medium

import android.os.Build
import java.io.File

/**
 * Detects virtualized Android compatibility containers (such as HarmonyOS NEXT's
 * DroiTong / ZhuoyiTong and EasyAbroad) where the guest Android runtime runs
 * inside an isolated container without direct hardware control over the host
 * Wi-Fi radio.
 *
 * Inside these containers:
 *  - Outbound IPv4 TCP sockets (`Socket.connect` to LAN peers) and bridged
 *    BLE / Bluetooth sockets work.
 *  - Hardware-level Wi-Fi P2P (`WifiP2pManager`), local-only soft-AP
 *    (`WifiManager.startLocalOnlyHotspot`), `WifiNetworkSpecifier`, and
 *    Wi-Fi Aware (`WifiAwareManager`) cannot control the host OS's physical
 *    Wi-Fi adapter and either fail or stall until timeout.
 *
 * Note: AOSP-based HarmonyOS 3.x / 4.x runs natively on the device kernel
 * (not inside an `iSulad` / `lxc` container) and retains working Wi-Fi P2P,
 * so generic `ohos` build properties are intentionally NOT treated as
 * container markers on their own.
 */
public object RuntimeEnvironmentDetector {
    private val CONTAINER_CGROUP_TOKENS: List<String> =
        listOf(
            "isulad",
            "lxc",
            "docker",
            "zhuoyi",
            "droitong",
            "easyabroad",
        )

    private val CONTAINER_HINT_TOKENS: List<String> =
        listOf(
            "zhuoyi",
            "droitong",
            "easyabroad",
            "ark_container",
            "aosp_container",
            "ohos_container",
        )

    private val CONTAINER_PROPERTY_KEYS: List<String> =
        listOf(
            "ro.boot.container",
            "ro.container.type",
            "ro.product.system.model",
            "ro.product.vendor.model",
            "persist.sys.container",
        )

    /**
     * Returns `true` when the current process is running inside an Android
     * compatibility container rather than directly on bare-metal Android or
     * AOSP-based HarmonyOS 3.x/4.x.
     */
    @JvmStatic
    public fun isCompatibilityContainer(): Boolean =
        isCompatibilityContainer(
            cgroupTextProvider = ::readSelfCgroup,
            propertyReader = ::readSystemProperty,
            buildFields =
                listOf(
                    Build.FINGERPRINT.orEmpty(),
                    Build.HARDWARE.orEmpty(),
                    Build.BOARD.orEmpty(),
                    Build.DEVICE.orEmpty(),
                    Build.PRODUCT.orEmpty(),
                ),
        )

    internal fun isCompatibilityContainer(
        cgroupTextProvider: () -> String?,
        propertyReader: (String) -> String?,
        buildFields: List<String>,
    ): Boolean {
        val cgroupLower = cgroupTextProvider()?.lowercase().orEmpty()
        val buildCombined = buildFields.joinToString(" ").lowercase()
        return CONTAINER_CGROUP_TOKENS.any(cgroupLower::contains) ||
            CONTAINER_HINT_TOKENS.any(buildCombined::contains) ||
            matchesContainerProperties(propertyReader)
    }

    private fun matchesContainerProperties(propertyReader: (String) -> String?): Boolean =
        CONTAINER_PROPERTY_KEYS.any { key ->
            val value = propertyReader(key)?.trim().orEmpty()
            if (value.isEmpty()) {
                false
            } else {
                val isExplicitContainerFlag =
                    (key == "ro.boot.container" || key == "ro.container.type" || key == "persist.sys.container") &&
                        value != "0" &&
                        !value.equals("false", ignoreCase = true)
                isExplicitContainerFlag || CONTAINER_HINT_TOKENS.any(value.lowercase()::contains)
            }
        }

    private fun readSelfCgroup(): String? =
        runCatching {
            val file = File("/proc/self/cgroup")
            if (file.canRead()) file.readText() else null
        }.getOrNull()

    private fun readSystemProperty(key: String): String? =
        runCatching {
            val clazz = Class.forName("android.os.SystemProperties")
            val getter = clazz.getMethod("get", String::class.java)
            getter.invoke(null, key) as? String
        }.getOrNull()
}
