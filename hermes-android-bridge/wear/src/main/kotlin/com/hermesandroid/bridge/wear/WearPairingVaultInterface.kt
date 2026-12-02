package com.hermesandroid.bridge.wear

/**
 * W30 M2-L ([L9] Design §9 — Uhren-Seitenspeicher): reines Vault-Verband-Interface
 * des Pairings auf der Uhr — `pairingCodeB64` und `relayUrl` leben NUR im
 * app-privaten Vault-Bestand (Muster relay_url.v1 aus dem Handy-PairingManager,
 * Beweis #6), NIE Prefs-Klartext. Mit [L1] erreicht kein Passwort die Uhr —
 * es gibt kein Passwort-Feld im Vault.
 *
 * Identity-Verband: die privaten Keys verbleiben gespiegelt (Sealing über
 * AndroidKeyStore am PC-Welle-Schritt — dieses Interface ist der Seam wie der
 * :core IdentityStore-Verband); der Frame-Weg trägt NUR pubs.
 *
 * Diese Datei ist PURE JVM (kein Android-Import) — der Verband ist am
 * JVM-Test-Verband des [WearPairingEngine] injizierbar.
 */
interface WearPairingVault {

    /** Konfig-Spiegel (Re-Provision [L2] ersetzt Code+URL ATOMAR im Sinn der Welle). */
    fun savePairConfig(relayUrl: String, pairingCodeB64: String)
    fun savedRelayUrl(): String?
    fun savedPairingCodeB64(): String?

    /**
     * W31-R4: das PAAR als EIN Lese-Zug — für die Aufrufer, die Beide Werte
     * gemeinsam verbrauchen (Engine-isNewConfig-Vergleich, FreshPlan-Bau).
     * Ohne diesen atomaren Zug las der Reader bei Rotation ein GERISSENES
     * Paar (URL-Welle i + Code-Welle i-1) und baute den Plan gegen das
     * halb-rotierte Paar (Verband siehe [WearPairingFileVault]-KDoc).
     */
    fun savedPairConfig(): Pair<String?, String?>

    /** Uhr-EIGENE Geräte-Kennung (UUID — erzeugt AUF der Uhr, Vault-Norm Beweis #6). */
    fun deviceId(): String

    /** Identity-Spiegel (privates Material verlässt die Uhr nie; Frames NUR pubs). */
    fun saveIdentity(keys: WearIdentityKeys)
    fun savedIdentity(): WearIdentityKeys?
}

/** X25519-Kinder der Identity (IK + SPK) — Raw-Wire-Norm wie /key_publish. */
class WearIdentityKeys(
    val idPrivRaw: ByteArray,
    val idPubHex: String,
    val spkPrivRaw: ByteArray,
    val spkPubHex: String,
)
