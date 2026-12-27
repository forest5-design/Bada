/*
 * Copyright 2026 Bada contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.bluehouse.bada.discovery.medium

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import dev.bluehouse.bada.discovery.aware.WifiAwareMediumProvider
import dev.bluehouse.bada.discovery.wifi.hotspot.WifiHotspotMediumProviderFactory
import dev.bluehouse.bada.protocol.medium.Medium
import dev.bluehouse.bada.protocol.medium.MediumLadder
import dev.bluehouse.bada.protocol.medium.MediumProvider
import dev.bluehouse.bada.protocol.medium.MediumRegistry
import dev.bluehouse.bada.protocol.medium.UpgradePathCredentials
import dev.bluehouse.bada.protocol.medium.UpgradedTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Convenience factories that assemble a [MediumRegistry] populated with
 * the per-medium adapters this module ships. Lives in
 * `:discovery-android` (not `:core-protocol`) because the providers
 * themselves bind to `android.bluetooth.*` / `android.net.*` types and
 * cannot live in the JVM-only protocol module.
 *
 * Phase 4 sub-issue #54 wires up the orchestrator hook that consumes
 * these registries from the foreground receiver service and the
 * outbound send activity.
 */
public object MediumRegistries {
    private const val TAG = "BadaMediumRegistry"
    private const val LAN_UPGRADE_CONNECT_TIMEOUT_MS = 5_000
    private const val MAX_TCP_PORT = 0xFFFF

    /**
     * Build a registry containing the Wi-Fi LAN default plus every
     * Android Phase 4 medium provider shipped by this module.
     *
     * Each provider owns its own SDK / feature / runtime-permission
     * gates. Unsupported providers remain registered but report
     * `isSupported() == false`, so [MediumRegistry.supportedMediums]
     * naturally falls back to the mediums available on the current
     * device.
     */
    @JvmStatic
    public fun defaultForContext(
        context: Context,
        ladder: MediumLadder = MediumLadder.Default,
    ): MediumRegistry =
        MediumRegistry(
            providers = defaultProviders(context),
            ladder = ladder,
        )

    /**
     * Open list of providers the registry should advertise. Exposed so
     * tests (and the eventual #54 orchestrator hook) can compose a
     * registry with extra fakes or with a subset of the production
     * providers.
     */
    @JvmStatic
    public fun defaultProviders(context: Context): List<MediumProvider> {
        val appContext = context.applicationContext
        val wifiDirectProvider = WifiDirectMediumProvider(appContext)
        return buildList {
            // Wi-Fi LAN provider matches the Phase 1 default and also
            // adopts receiver-offered WIFI_LAN upgrade sockets when a
            // session bootstrapped over BLE/Bluetooth (for example inside
            // HarmonyOS NEXT containers where NAT isolates mDNS multicast
            // but allows outbound IPv4 TCP).
            add(WifiLanClientMediumProvider(appContext))
            add(WifiAwareMediumProvider(appContext))
            add(wifiDirectProvider)
            add(WifiHotspotMediumProviderFactory.create(appContext))
            add(BleGattMediumProvider(appContext))
            add(BleL2capMediumProvider(appContext).asProvider())
            // Register Bluetooth Classic RFCOMM as an upgrade target when
            // Wi-Fi Direct is unavailable (e.g. HarmonyOS NEXT DroiTong /
            // EasyAbroad containers or missing P2P support), so BLE-only
            // bootstraps can still upgrade onto a payload-capable stream.
            if (!wifiDirectProvider.isSupported()) {
                add(BluetoothRfcommMediumProvider(appContext))
            }
        }
    }

    /**
     * Wi-Fi LAN provider that supports both the Phase 1 LAN capability
     * marker and client-side adoption of `UpgradePathCredentials.WifiLan`
     * offers received over an off-LAN bootstrap channel.
     */
    private class WifiLanClientMediumProvider(
        private val context: Context,
    ) : MediumProvider {
        override val medium: Medium = Medium.WIFI_LAN

        override fun isSupported(): Boolean = true

        override fun supportsClientUpgrade(): Boolean = isLanNetworkConnected(context)

        @Suppress("ReturnCount")
        override suspend fun adoptUpgrade(credentials: UpgradePathCredentials): UpgradedTransport? {
            if (credentials !is UpgradePathCredentials.WifiLan) return null
            if (credentials.port !in 1..MAX_TCP_PORT) return null
            val address =
                runCatching { InetAddress.getByAddress(credentials.ipAddress) }
                    .getOrNull() ?: return null
            if (address.isLoopbackAddress || address.isAnyLocalAddress) return null
            if (address is Inet6Address && address.isLinkLocalAddress && address.scopeId == 0) {
                return null
            }
            return withContext(Dispatchers.IO) {
                val socket = Socket()
                try {
                    socket.connect(
                        InetSocketAddress(address, credentials.port),
                        LAN_UPGRADE_CONNECT_TIMEOUT_MS,
                    )
                    runCatching { socket.tcpNoDelay = true }
                    UpgradedTransport.SocketBacked(Medium.WIFI_LAN, socket)
                } catch (e: IOException) {
                    Log.w(
                        TAG,
                        "WIFI_LAN client upgrade connect failed to ${address.hostAddress}:${credentials.port}",
                        e,
                    )
                    runCatching { socket.close() }
                    null
                }
            }
        }
    }

    private fun isLanNetworkConnected(context: Context): Boolean {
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
