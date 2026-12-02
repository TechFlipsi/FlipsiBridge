package com.hermesandroid.bridge.wear

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * W30 M2-L ([L9] Design §9): Datei-Vault auf der Uhr — exakt das Handy-Muster
 * (PairingManager VAULT_DIR/VAULT_FILE-Ketten): getDir("vault", MODE_PRIVATE),
 * Einzel-Dateien, atomarer tmp+rename-Tausch (Welle 12: kein delete-erste-
 * Fenster mehr). Verband siehe [WearPairingVaultInterface].
 *
 * Identity-Zeile JSON über [WireJson] (selber Spiegel wie die Frames —
 * Gson-kompatibel, kein neuer Draht). KEINE Prefs-Verbindungen ([L9]).
 *
 * W31-R4 (gms-Callback-Serialisierung, D1-F2-Muster): EIN Monitor über ALLE
 * Vault-Züge (@Synchronized je Methode). savePairConfig schreibt das PAAR
 * relay_url ⊔ pairing_code über ZWEI Dateien — der gms-Bein-Faden speichert
 * je cfg-Empfang, der Relay-Loop-Faden liest das Paar je Retry-Runde
 * (freshPlan) und der Brücken-/VM-Faden je beginConnectWave. Ohne Monitor
 * las der Reader ein GERISSENES Paar (neue URL + alter Code) — der Plan
 * wäre gegen das halb-rotierte Paar gebaut. deviceId hatte bereits seinen
 * @Synchronized-Zug (Jäger4 F5); dieselbe Sich-Sehen-Regel gilt jetzt für
 * alle Züge.
 */
class WearPairingFileVault(context: Context) : WearPairingVault {

    private companion object {
        const val VAULT_DIR = "vault"
        const val RELAY_URL_FILE = "relay_url.v1"
        const val PAIR_CODE_FILE = "pairing_wear_code.v1"
        const val DEVICE_FILE = "pairing_wear_device.v1"
        const val IDENTITY_FILE = "pairing_wear_identity.v1"
    }

    private val dir: File = context.getDir(VAULT_DIR, Context.MODE_PRIVATE)

    private fun file(name: String): File = File(dir, name)

    private fun readText(name: String): String? = runCatching {
        val f = file(name)
        if (!f.exists()) return null
        val text = f.readText().trim()
        if (text.isBlank()) null else text
    }.getOrNull()

    private fun writeText(name: String, value: String): Boolean = runCatching {
        val f = file(name)
        // Atomarer Tausch (Jäger3 F5/Jäger4 F13): tmp-Datei VOLL schreiben,
        // dann rename — schlägt der Schreibweg fehl (ENOSPC am Uhren-Flash,
        // Prozess-Tod), weil der alte Stand vorher weg ist, passiert das NICHT
        // mehr: der gute Stand bleibt. POSIX rename ersetzt atomar (Linux/
        // Android); der Delete-Fallback greift NUR nach einem rename-Fehlschlag.
        val tmp = file("$name.tmp")
        tmp.writeText(value)
        if (tmp.renameTo(f)) return@runCatching true
        f.delete()
        tmp.renameTo(f)
    }.getOrDefault(false)

    @Synchronized
    override fun savePairConfig(relayUrl: String, pairingCodeB64: String) {
        writeText(RELAY_URL_FILE, relayUrl.trim())
        writeText(PAIR_CODE_FILE, pairingCodeB64.trim())
    }

    @Synchronized
    override fun savedRelayUrl(): String? = readText(RELAY_URL_FILE)

    @Synchronized
    override fun savedPairingCodeB64(): String? = readText(PAIR_CODE_FILE)

    /** W31-R4: das PAAR in EINEM Monitor-Zug (kein Torn-Pair je Rotation). */
    @Synchronized
    override fun savedPairConfig(): Pair<String?, String?> =
        readText(RELAY_URL_FILE) to readText(PAIR_CODE_FILE)

    /** Erst-Lese-RM-Raum gesichert (Jäger4 F5-Nachbar): kein Doppel-UUID-Verband. */
    @Synchronized
    override fun deviceId(): String {
        val stored = readText(DEVICE_FILE)
        if (!stored.isNullOrBlank()) return stored
        val fresh = UUID.randomUUID().toString()
        writeText(DEVICE_FILE, fresh)
        return fresh
    }

    @Synchronized
    override fun saveIdentity(keys: WearIdentityKeys) {
        writeText(
            IDENTITY_FILE,
            WireJson.write(
                WireJson.obj(
                    "idPriv" to WireHex.encode(keys.idPrivRaw),
                    "idPub" to keys.idPubHex,
                    "spkPriv" to WireHex.encode(keys.spkPrivRaw),
                    "spkPub" to keys.spkPubHex,
                ),
            ),
        )
    }

    @Synchronized
    override fun savedIdentity(): WearIdentityKeys? {
        val map = readText(IDENTITY_FILE)?.let { WireJson.parseObject(it) } ?: return null
        val idPriv = WireHex.decode(map?.get("idPriv") as? String ?: return null) ?: return null
        val idPub = map?.get("idPub") as? String ?: return null
        val spkPriv = WireHex.decode(map?.get("spkPriv") as? String ?: return null) ?: return null
        val spkPub = map?.get("spkPub") as? String ?: return null
        if (idPriv.isEmpty() || spkPriv.isEmpty() || idPub.isBlank() || spkPub.isBlank()) return null
        return WearIdentityKeys(idPriv, idPub, spkPriv, spkPub)
    }
}
