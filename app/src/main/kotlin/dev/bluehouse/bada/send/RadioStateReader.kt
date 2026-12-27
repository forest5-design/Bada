/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.send

import android.bluetooth.BluetoothManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Lightweight Android helper that reads the current Bluetooth and Wi-Fi
 * state without requiring extra permissions (#209).
 *
 * - **Bluetooth**: [BluetoothManager.adapter]?.[isEnabled][android.bluetooth.BluetoothAdapter.isEnabled]
 *   does NOT require BLUETOOTH_CONNECT — no new permission is added. A
 *   null adapter (device has no BT hardware) is treated as "not enabled".
 *
 * - **Wi-Fi / LAN**: [ConnectivityManager.getNetworkCapabilities] with
 *   [NetworkCapabilities.TRANSPORT_WIFI] or
 *   [NetworkCapabilities.TRANSPORT_ETHERNET] (used by Android compatibility
 *   containers such as DroiTong / EasyAbroad on HarmonyOS NEXT to bridge
 *   the host's Wi-Fi network) requires only ACCESS_NETWORK_STATE, which
 *   is already declared in the manifest.
 */
internal class RadioStateReader(
    private val context: Context,
) {
    /** `true` when the Bluetooth adapter exists and is currently on. */
    fun isBluetoothEnabled(): Boolean {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter?.isEnabled == true
    }

    /** `true` when an active or underlying network is a Wi-Fi or bridged Ethernet LAN connection. */
    fun isWifiConnected(): Boolean {
        val cm =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
        val activeCaps = cm.getNetworkCapabilities(cm.activeNetwork)
        @Suppress("DEPRECATION")
        return activeCaps?.hasLanTransport() == true ||
            cm.allNetworks.any { network ->
                cm.getNetworkCapabilities(network)?.hasLanTransport() == true
            }
    }

    private fun NetworkCapabilities.hasLanTransport(): Boolean =
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
}
