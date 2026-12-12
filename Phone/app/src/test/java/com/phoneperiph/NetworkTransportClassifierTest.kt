package com.phoneperiph

import com.phoneperiph.transport.LocalNetworkInterface
import com.phoneperiph.transport.classifySessionTransport
import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkTransportClassifierTest {

    @Test
    fun `classifies usb tether, wifi, and other interfaces accurately`() {
        val interfaces = listOf(
            LocalNetworkInterface(name = "rndis0", ipv4Address = "10.245.127.5", isUsbTether = true),
            LocalNetworkInterface(name = "wlan0", ipv4Address = "192.168.0.104", isUsbTether = false),
            LocalNetworkInterface(name = "eth0", ipv4Address = "172.16.0.2", isUsbTether = false)
        )

        val usb = classifySessionTransport("10.245.127.5", interfaces)
        assertEquals("USB tether", usb.transportType)
        assertEquals("rndis0", usb.interfaceName)

        val wifi = classifySessionTransport("192.168.0.104", interfaces)
        assertEquals("WIFI", wifi.transportType)
        assertEquals("wlan0", wifi.interfaceName)

        val callbackWifi = classifySessionTransport(
            "172.16.0.2",
            interfaces,
            wifiInterfaceNames = setOf("eth0")
        )
        assertEquals("WIFI", callbackWifi.transportType)
        assertEquals("eth0", callbackWifi.interfaceName)

        val other = classifySessionTransport("172.16.0.2", interfaces)
        assertEquals("OTHER", other.transportType)
        assertEquals("eth0", other.interfaceName)
    }
}
