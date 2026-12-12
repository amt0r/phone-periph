package com.phoneperiph.transport

import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalNetworkInterface(
    val name: String,
    val ipv4Address: String,
    val isUsbTether: Boolean
)

data class SessionTransportInfo(
    val transportType: String,
    val interfaceName: String,
    val localIp: String
)

fun classifySessionTransport(
    localIp: String,
    interfaces: List<LocalNetworkInterface>,
    wifiInterfaceNames: Set<String> = emptySet()
): SessionTransportInfo {
    val matched = interfaces.firstOrNull { it.ipv4Address == localIp }
    if (matched == null) {
        return SessionTransportInfo(
            transportType = "OTHER",
            interfaceName = "unknown",
            localIp = localIp
        )
    }
    val lowerName = matched.name.lowercase()
    val transportType = when {
        matched.isUsbTether -> "USB tether"
        wifiInterfaceNames.contains(matched.name) ||
            lowerName.startsWith("wlan") ||
            lowerName.startsWith("wifi") -> "WIFI"
        else -> "OTHER"
    }
    return SessionTransportInfo(
        transportType = transportType,
        interfaceName = matched.name,
        localIp = localIp
    )
}

object NetworkInterfaceEnumerator {
    fun listUpIpv4Interfaces(): List<LocalNetworkInterface> {
        val result = mutableListOf<LocalNetworkInterface>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            val isUp = runCatching { iface.isUp && !iface.isLoopback }.getOrDefault(false)
            if (!isUp) continue

            val name = iface.name.orEmpty()
            val lower = name.lowercase()
            val isUsb = lower.startsWith("rndis") || lower.startsWith("ncm") || lower.contains("usb")

            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val hostAddr = addr.hostAddress ?: continue
                    result.add(
                        LocalNetworkInterface(
                            name = name,
                            ipv4Address = hostAddr,
                            isUsbTether = isUsb
                        )
                    )
                }
            }
        }
        return result.sortedWith(
            compareByDescending<LocalNetworkInterface> { it.isUsbTether }
                .thenBy { it.name }
                .thenBy { it.ipv4Address }
        )
    }
}
