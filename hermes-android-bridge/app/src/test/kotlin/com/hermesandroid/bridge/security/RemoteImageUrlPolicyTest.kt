package com.hermesandroid.bridge.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SE9 (07.12.2026): Bild-Link-Prüfpolitik — nur https, gar keine Adressen
 * des eigenen Geräts oder des lokalen Netzes. Reine Funktion, JVM-Test.
 */
class RemoteImageUrlPolicyTest {

    @Test
    fun `nur https überlebt`() {
        assertTrue(RemoteImageUrlPolicy.isAllowed("https://example.com/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("http://example.com/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("ftp://example.com/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed(null))
        assertFalse(RemoteImageUrlPolicy.isAllowed("   "))
        assertFalse(RemoteImageUrlPolicy.isAllowed("www.example.com/bild.jpg"))
    }

    @Test
    fun `localhost und loopback abgelehnt`() {
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://localhost/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://127.0.0.1/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://127.9.9.9/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://[::1]/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://bild.localhost/i.png"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://0.0.0.0/x.png"))
    }

    @Test
    fun `privat-netze abgelehnt`() {
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://192.168.178.34/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://10.0.0.5/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://172.16.0.1/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://172.31.9.9/bild.jpg"))
        // 172.0–15 und 172.32+ sind ÖFFNETlich und bleiben erlaubt.
        assertTrue(RemoteImageUrlPolicy.isAllowed("https://172.15.0.1/bild.jpg"))
        assertTrue(RemoteImageUrlPolicy.isAllowed("https://172.32.0.1/bild.jpg"))
    }

    @Test
    fun `link-local ipv4 und ipv6 abgelehnt`() {
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://169.254.4.4/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://[fe80::5]/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://[fe80::1%25wlan0]/bild.jpg"))
    }

    @Test
    fun `ipv4-eingebettete ipv6-loopback abgelehnt`() {
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://[::ffff:127.0.0.1]/bild.jpg"))
        assertFalse(RemoteImageUrlPolicy.isAllowed("https://[::ffff:192.168.0.9]/bild.jpg"))
        assertTrue(RemoteImageUrlPolicy.isAllowed("https://[::ffff:8.8.8.8]/bild.jpg"))
    }

    @Test
    fun `echte welt-adressen bleiben erlaubt`() {
        assertTrue(RemoteImageUrlPolicy.isAllowed("https://example.org:8443/img/x.png?size=xl"))
        assertTrue(RemoteImageUrlPolicy.isAllowed("HTTPS://Example.COM/Bild.JPG"))
    }
}
