package com.hermesandroid.bridge.chat

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * SE4: Verlauf-Chiffre — der Inhalt des Chat-Verlaufs wird verschlüsselt
 * gespeichert (Schlüssel im AndroidKeyStore, Vorbild PairingCodeCipher /
 * Commit 06e67a5). Der AndroidKeyStore ist JVM-Test nicht auflösbar — darum
 * beweist dieser Test die SEMANTIK mit einer JCE-Mock-Chiffre (Parität zur
 * HistorySealRulesTest-Mock-Key-Weise):
 *
 * - Ohne Chiffre (Keystore-Ausfall) bleibt die Zeile Klartext — KEIN Daten-
 *   verlust (Store schreibt wie in 0.20.0 weiter, laut protokolliert).
 * - Mit Chiffre trägt jede Disk-Zeile nur Ciphertext (Exfiltrat liest nichts).
 * - Alt-Klartext-Bestand wird beim ERSTEN LESEN verlustfrei umgezogen
 *   (Migration), danach keine Klartext-Zeile mehr auf der Platte.
 * - Keystore-Ausfall beim Lesen: Zeilen werden übersprungen, die Platte
 *   bleibt UNVERÄNDERT (kein destructives Lesen); kehrt die Chiffre zurück,
 *   ist der Bestand vollständig da.
 */
class ChatHistoryVaultTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val key = SecretKeySpec(ByteArray(32) { (it * 7 + 11).toByte() }, "AES")

    /** JCE-Mock (JVM-rein) — gleiche GCM-Stuktur wie AndroidChatHistoryKey. */
    private class JceCipher(private val secret: SecretKeySpec) : ChatHistoryVault.VaultCipher {
        override fun seal(plain: String): String? = runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, secret)
            val blob = c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
            java.util.Base64.getEncoder().encodeToString(blob)
        }.getOrNull()

        override fun open(blob: String): String? = runCatching {
            val raw = java.util.Base64.getDecoder().decode(blob)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(
                Cipher.DECRYPT_MODE,
                secret,
                GCMParameterSpec(128, raw.copyOfRange(0, 12)),
            )
            String(c.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        }.getOrNull()
    }

    /** Steht für Keystore-Ausfall: seal/open liefern nie etwas. */
    private class BrokenCipher : ChatHistoryVault.VaultCipher {
        override fun seal(plain: String): String? = null
        override fun open(blob: String): String? = null
    }

    @Before
    fun resetStoreCipher() {
        ChatHistoryStore.vaultCipherForTest(null)
        ChatHistoryStore.clearSealBreachForTest()
    }

    @After
    fun clearStoreCipher() {
        ChatHistoryStore.vaultCipherForTest(null)
    }

    private fun entry(seq: Long, text: String) = ChatHistoryStore.Entry(
        seq = seq,
        agentId = "alpha",
        chatId = "chat-se4",
        fromAgent = false,
        text = text,
        time = "07:52",
    )

    // ── Reine Chiffre-Semantik ──────────────────────────────────────────────

    @Test
    fun ohneChiffreBleibtZeileKlartextKeinVerlust() {
        val stored = ChatHistoryVault.encodeLine("Geheime Bubble 07:52", null)
        assertEquals("Geheime Bubble 07:52", stored)
        assertFalse(ChatHistoryVault.isEncryptedLine(stored))
        // Ausfall beim Lesen unmarkierter Alt-Zeilen: unverändert durch.
        assertEquals("Geheime Bubble 07:52", ChatHistoryVault.decodeLine(stored, null))
        assertEquals("Geheime Bubble 07:52", ChatHistoryVault.decodeLine(stored, BrokenCipher()))
        // seal-Ausfall mit Chiffre → ebenfalls Klartext-Fallback.
        assertEquals("Geheime Bubble 07:52", ChatHistoryVault.encodeLine("Geheime Bubble 07:52", BrokenCipher()))
    }

    @Test
    fun rundtripVerschluesseltUndTamperedFehl() {
        val cipher = JceCipher(key)
        val plain = "Bubble mit Ümläuten & Sonderzeichen \"\\n bleibt eine Zeile\""
        val stored = ChatHistoryVault.encodeLine(plain, cipher)
        assertTrue(ChatHistoryVault.isEncryptedLine(stored))
        assertTrue(stored.startsWith(ChatHistoryVault.FORMAT_MARKER))
        assertFalse(stored.contains("Ümläuten"))
        assertEquals(plain, ChatHistoryVault.decodeLine(stored, cipher))
        // Manipulierter Ciphertext: null (fail-closed je Zeile), nie Crash.
        val tampered = stored.dropLast(4) + "AAAA"
        assertEquals(null, ChatHistoryVault.decodeLine(tampered, cipher))
        assertEquals(null, ChatHistoryVault.decodeLine(ChatHistoryVault.FORMAT_MARKER + "kein-base64!!", cipher))
    }

    @Test
    fun migrationsEntscheidungMatrix() {
        val plainFile = listOf("{\"plain\":true}", ChatHistoryVault.FORMAT_MARKER + "AAAA")
        val sealedFile = listOf(
            ChatHistoryVault.FORMAT_MARKER + "AAAA",
            ChatHistoryVault.FORMAT_MARKER + "BBBB",
        )
        // Klartext + Chiffre → umziehen (beim ersten Lesen).
        assertTrue(ChatHistoryVault.migrationPending(plainFile, JceCipher(key)))
        // Kein Klartext mehr → nichts zu tun (keine Rewrite-Schleife).
        assertFalse(ChatHistoryVault.migrationPending(sealedFile, JceCipher(key)))
        // Ohne Chiffre wird NIEMALS umgeschrieben (Offenbetrieb wie 0.20.0).
        assertFalse(ChatHistoryVault.migrationPending(plainFile, null))
        // Kaputte Chiffre ≠ OHNE Chiffre: der Mischstand bleibt AUSSTÄNDIG.
        // Der Leselauf versucht den Umzug verlustfrei (encodeLine fällt bei
        // Chiffre-Ausfall bewusst auf Klartext zurück — SE4-AUSFALL-FALLE,
        // ChatHistoryVault.kt:28-33, ChatHistoryStore.load/loadAll schreiben
        // das Bestand 1:1 zurück), sobald der Keystore wieder antwortet,
        // migriert der nächste Leselauf den Mischstand komplett über.
        assertTrue(ChatHistoryVault.migrationPending(plainFile, BrokenCipher()))
        // Leere Datei = nichts zu tun.
        assertFalse(ChatHistoryVault.migrationPending(emptyList(), JceCipher(key)))
    }

    // ── Store-Verband (App-Praxis mit injizierter Mock-Chiffre) ─────────────

    @Test
    fun storeAppendVerschluesseltUndRoundtripLiefertKlartext() {
        val root = tmp.newFolder("chat_history")
        ChatHistoryStore.vaultCipherForTest(JceCipher(key))
        ChatHistoryStore.append(root, entry(1_000L, "Klartextgeheimnis 1"))
        ChatHistoryStore.append(root, entry(2_000L, "Klartextgeheimnis 2"))

        val file = ChatHistoryStore.fileFor(root, "alpha")
        val disk = file.readLines().filter { it.isNotBlank() }
        assertEquals(2, disk.size)
        assertTrue(disk.all { ChatHistoryVault.isEncryptedLine(it) })
        // Auf der Platte steht kein Klartext-Text mehr.
        val diskText = file.readText()
        assertFalse(diskText.contains("Klartextgeheimnis"))

        val loaded = ChatHistoryStore.load(root, "alpha")
        assertEquals(listOf("Klartextgeheimnis 1", "Klartextgeheimnis 2"), loaded.map { it.text })
        assertEquals(listOf(1_000L, 2_000L), loaded.map { it.seq })
    }

    @Test
    fun altKlartextBestandWirdBeimErstenLesenVerlustfreiUmgezogen() {
        val root = tmp.newFolder("chat_history")
        // Alt-Bestand 0.20.0 nachspielen: ohne Chiffre Klartext ablegen.
        ChatHistoryStore.vaultCipherForTest(BrokenCipher())
        ChatHistoryStore.append(root, entry(1_000L, "Hallo vom Alt-Bestand"))
        ChatHistoryStore.append(root, entry(2_000L, "Antwort im Alt-Bestand"))
        val file = ChatHistoryStore.fileFor(root, "alpha")
        val altDisk = file.readLines().filter { it.isNotBlank() }
        assertTrue(altDisk.all { !ChatHistoryVault.isEncryptedLine(it) })
        assertTrue(file.readText().contains("Hallo vom Alt-Bestand"))

        // ERSTES Lesen mit Chiffre → Migration ohne Verlust.
        ChatHistoryStore.vaultCipherForTest(JceCipher(key))
        val loaded = ChatHistoryStore.load(root, "alpha")
        assertEquals(listOf("Hallo vom Alt-Bestand", "Antwort im Alt-Bestand"), loaded.map { it.text })

        val migrated = file.readLines().filter { it.isNotBlank() }
        assertEquals(2, migrated.size)
        assertTrue(migrated.all { ChatHistoryVault.isEncryptedLine(it) })
        val migratedText = file.readText()
        assertFalse(migratedText.contains("Hallo vom Alt-Bestand"))
        assertFalse(migratedText.contains("Antwort im Alt-Bestand"))

        // Zweites Lesen („neuer Prozess“): Migration läuft nicht erneut auf,
        // Bestand identisch.
        val reloaded = ChatHistoryStore.load(root, "alpha")
        assertEquals(loaded.map { it.seq }, reloaded.map { it.seq })
        assertEquals(
            migrated.map { it.take(24) },
            file.readLines().filter { it.isNotBlank() }.map { it.take(24) },
        )
    }

    @Test
    fun keystoreAusfallBeimLesenLaesstPlatteUnveraendert() {
        val root = tmp.newFolder("chat_history")
        ChatHistoryStore.vaultCipherForTest(JceCipher(key))
        ChatHistoryStore.append(root, entry(1_000L, "Klartextgeheimnis"))
        val before = ChatHistoryStore.fileFor(root, "alpha").readText()
        assertEquals("Klartextgeheimnis", ChatHistoryStore.load(root, "alpha").first().text)

        // Ausfall beim Lesen: verschlüsselte Zeilen werden übersprungen —
        // aber die PLATTE bleibt byte-genau UNVERÄNDERT (kein destructives
        // Lesen, kein Kürzen über die unlesbaren Zeilen hinweg).
        ChatHistoryStore.vaultCipherForTest(BrokenCipher())
        assertTrue(ChatHistoryStore.load(root, "alpha").isEmpty())
        assertEquals(before, ChatHistoryStore.fileFor(root, "alpha").readText())

        // Chiffre zurück → Bestand vollständig da (kein Verlust).
        ChatHistoryStore.vaultCipherForTest(JceCipher(key))
        assertEquals("Klartextgeheimnis", ChatHistoryStore.load(root, "alpha").first().text)
    }

    @Test
    fun ausfallBeimAppendFaelltAufKlartextZurueckUndHeiltBeimNaechstenLesen() {
        val root = tmp.newFolder("chat_history")
        ChatHistoryStore.vaultCipherForTest(JceCipher(key))
        ChatHistoryStore.append(root, entry(1_000L, "verschlüsselt weg"))
        // Ausfall fällt auf Klartext zurück (Parität PairingCodeCipher).
        ChatHistoryStore.vaultCipherForTest(BrokenCipher())
        ChatHistoryStore.append(root, entry(2_000L, "Klartext wegen Ausfall"))
        val mixedDisk = ChatHistoryStore.fileFor(root, "alpha").readLines().filter { it.isNotBlank() }
        assertTrue(mixedDisk[0].startsWith(ChatHistoryVault.FORMAT_MARKER))
        assertFalse(ChatHistoryVault.isEncryptedLine(mixedDisk[1]))

        // Chiffre zurück → Migration heilt den Mischstand verlustfrei.
        ChatHistoryStore.vaultCipherForTest(JceCipher(key))
        val loaded = ChatHistoryStore.load(root, "alpha")
        assertEquals(listOf("verschlüsselt weg", "Klartext wegen Ausfall"), loaded.map { it.text })
        val healed = ChatHistoryStore.fileFor(root, "alpha").readLines().filter { it.isNotBlank() }
        assertTrue(healed.all { ChatHistoryVault.isEncryptedLine(it) })
        assertFalse(ChatHistoryStore.fileFor(root, "alpha").readText().contains("Klartext wegen Ausfall"))
    }

    @Test
    fun mergeBackfillSchreibtVerschluesseltUndLiestKlartext() {
        val root = tmp.newFolder("chat_history")
        ChatHistoryStore.vaultCipherForTest(JceCipher(key))
        ChatHistoryStore.append(root, entry(1_000L, "Bestand"))
        val fresh = entry(500L, "Rest-Verlauf vom Server")
        val added = ChatHistoryStore.mergeBackfill(root, "alpha", listOf(fresh))
        assertEquals(1, added)

        val disk = ChatHistoryStore.fileFor(root, "alpha")
            .readLines().filter { it.isNotBlank() }
        assertTrue(disk.all { ChatHistoryVault.isEncryptedLine(it) })
        val loaded = ChatHistoryStore.load(root, "alpha")
        assertEquals(listOf(500L, 1_000L), loaded.map { it.seq })
        assertEquals(listOf("Rest-Verlauf vom Server", "Bestand"), loaded.map { it.text })
    }
}
