package com.hermesandroid.bridge.auth

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.NotificationManager.IMPORTANCE_HIGH
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

/**
 * Single Source of Truth für den Kopplungscode (v0.11.0).
 *
 * Vorher gab es ZWEI Kopien (PairingManager "pairing_code" und RelayClient
 * "relay_pairing_code") — ein UI-Regenerate aktualisierte nur den ersten,
 * der WebSocket sandte weiter den ALTEN Code → 401/403 → Relay blockiert
 * die IP → "Verbindung stirbt plötzlich, ein neues Kopplungscode nötig".
 * Genau dieser Fehler ist ab jetzt strukturell unmöglich: RelayClient liest
 * den Code IMMER frisch über getCode() beim Connect-Versuch, es gibt keinen
 * zweiten Code-Speicher mehr.
 *
 * Persistenz-Härtung gegen die Vorfallskette (HyperOS 2 leert
 * hermes_bridge_prefs → stiller Regenerate → 403-Kaskade):
 *  - Code liegt ZUSÄTZLICH als Datei in app-privatem `getDir("vault")`
 *    (der typische HyperOS-Cleaner überlebt einen prefs-Wipe dort; völlig
 *    app-privat = kein Fremdzugriff ohne Root).
 *  - Bei leerem prefs wird SICHTBAR WIEDERHERGESTELLT (Event RESTORED);
 *    generiert wird nur noch, wenn auch die Vault-Datei weg ist — und das
 *    NIE still: sichtbare Notification + lastCodeEvent für die UI.
 *
 * SE2 (07.12.2026): der Code liegt ZUSÄTZLICH AES/GCM-verschlüsselt in den
 * Prefs (Schlüssel im AndroidKeyStore, siehe PairingCodeCipher); der
 * Klartext-Eintrag wird beim ERSTEN Lesen umgezogen und gelöscht. Bewusst
 * KEIN hartschaltiger "Tresor oder Tod": schlägt der Schlüsselspeicher ab,
 * bleibt der Klartext-Fallback sichtbar (Log) statt stiller Regenerate-
 * Falle. Bedrohungsmodell des Vaults bleibt der System-Cleaner, bei Root
 * ist ohnehin alles offen.
 *
 * SE16 (07.12.2026, Befund SE16): der Vault-Spiegel schrieb denselben Code
 * WEITERHIN im Klartext (nur die Prefs waren gehärtet) — der Spiegel
 * liegt ab jetzt ebenfalls verschlüsselt (Präfix enc1:, Umzug alter
 * Klartext-Werte beim ersten Lesen, Ausfall-Verband wie SE2: bleibt der
 * Schlüsselspeicher tot, bleibt der Spiegel lesbar + sichtbarer Log).
 * Reine Vorab-Entscheidung: [PairingVaultMigration] (JVM-getestet).
 */
object PairingManager {

    private const val TAG = "PairingManager"
    private const val PREFS_NAME = "hermes_bridge_prefs"
    private const val KEY_PAIRING_CODE = "pairing_code"
    /** SE2: verschlüsselte Ablage (AndroidKeyStore-Schlüssel) — ersetzt den Klartext. */
    private const val KEY_PAIRING_CODE_ENC = "pairing_code_enc"
    private const val KEY_CODE_EVENT = "last_code_event"
    private const val KEY_CODE_EVENT_AT = "last_code_event_at_ms"
    private const val VAULT_DIR = "vault"
    private const val VAULT_FILE = "pairing_code.v1"
    /** F2: Server-URL spiegelt im Vault — Prefs-Wipe darf die Adresse nicht mehr töten. */
    private const val KEY_SERVER_URL = "relay_server_url"
    private const val URL_FILE = "relay_url.v1"
    private const val CODE_LENGTH = 12
    private const val NOTIFY_ID_CODE_EVENT = 4201
    private const val NOTIFY_CHANNEL = "flipsibridge_code_events"

    /** Was als Letztes mit dem Code passiert ist — liest die UI für den Status. */
    enum class CodeEvent { NONE, REGENERATED, RESTORED }

    private val secureRandom = SecureRandom()

    private var prefs: SharedPreferences? = null

    /** K2-Fix (Kobold): @Volatile — getCode() liest vom OkHttp-IO-Thread aus,
     *  regenerateCode() schreibt vom Main-Thread; ohne @Volatile sah der WS
     *  den ALTEN Code (R1 in neuem Gewand, ARM-Visibility-Lücke). */
    @Volatile
    private var cachedCode: String? = null
    private var appContext: Context? = null

    @Volatile
    private var lastEvent: CodeEvent = CodeEvent.NONE

    fun init(context: Context) {
        // Robust gegen Mocks/ungewöhnliche Contexte (Alt-Tests mocken strikt):
        // ApplicationContext darf den Init nie schmettern.
        runCatching { appContext = context.applicationContext }
            .onFailure { appContext = null; Log.w(TAG, "appContext nicht setzbar: ${it.message}") }
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        ensureCodeExists()
    }

    /** Letztes Code-Ereignis + Zeitpunkt (UI-Status/Bericht). */
    fun getLastCodeEvent(): CodeEvent {
        if (lastEvent == CodeEvent.NONE) {
            // K7-Fix (Kobold): prefs-Korruption darf keine Exception bei JEDER
            // Composition werfen (Crash-Loop) — sauber auf NONE fallen.
            lastEvent = runCatching {
                CodeEvent.valueOf(
                    prefs?.getString(KEY_CODE_EVENT, CodeEvent.NONE.name) ?: CodeEvent.NONE.name
                )
            }.getOrDefault(CodeEvent.NONE)
        }
        return lastEvent
    }

    fun getLastCodeEventAtMs(): Long {
        return prefs?.getLong(KEY_CODE_EVENT_AT, 0L) ?: 0L
    }

    /**
     * Stellt das Feld des Codes sicher. Reihenfolge:
     * 1. Klartext-Pref (Alt-Stand) → SE2-UMZUG: verschlüsseln, enc-Eintrag
     *    schreiben, Klartext-Eintrag LÖSCHEN (die reine Entscheidung dazu
     *    liefert [PairingCodeMigration.decide], JVM-getestet).
     * 2. enc-Pref → entschlüsseln (AndroidKeyStore-Schlüssel).
     * 3. Beide leer, Vault gefüllt → WIEDERHERSTELLEN (sichtbares Event).
     * 4. Alles leer → NEU GENERIEREN (sichtbares Event, nie mehr still).
     */
    private fun ensureCodeExists() {
        val plain = prefs?.getString(KEY_PAIRING_CODE, "") ?: ""
        val enc = prefs?.getString(KEY_PAIRING_CODE_ENC, "") ?: ""
        when (PairingCodeMigration.decide(plain, enc)) {
            PairingCodeMigration.Decision.MIGRATE,
            PairingCodeMigration.Decision.RE_MIGRATE, -> {
                if (readVaultIfPossible().isNullOrBlank()) writeVault(plain)
                migratePlainToEncrypted(plain)
                return
            }
            PairingCodeMigration.Decision.USE_ENCRYPTED -> {
                val code = PairingCodeCipher.decrypt(enc)
                if (!code.isNullOrBlank()) {
                    if (readVaultIfPossible().isNullOrBlank()) writeVault(code)
                    cachedCode = code
                    return
                }
                // Entschlüsselung fehlgeschlagen (Keystore-Ausfall): die
                // Wiederherstellung läuft WEITER über den Vault (sichtbarer
                // Log; hier kein stiller Regenerate-Neustart erzwingen).
                Log.w(TAG, "enc-Pref nicht entschlüsselbar — Vault-Fallback läuft")
            }
            PairingCodeMigration.Decision.NEITHER -> {
                // fall-through: Vault/Regenerate-Kette unten.
            }
        }
        val vaultCode = readVaultIfPossible()
        if (!vaultCode.isNullOrBlank()) {
            if (storeEncrypted(vaultCode)) {
                prefs?.edit()?.putLong(KEY_CODE_EVENT_AT, System.currentTimeMillis())?.apply()
                cachedCode = vaultCode
            } else {
                // Verschlüsselung unmöglich → letzter Fallback (Bewusst-Entscheidung,
                // siehe PairingCodeCipher): Klartext-Pref bleibt/restauriert, sonst
                // stirbt die Kopplung still (Vorfall-Kette W-S).
                prefs?.edit()?.putString(KEY_PAIRING_CODE, vaultCode)?.apply()
                cachedCode = vaultCode
            }
            lastEvent = CodeEvent.RESTORED
            prefs?.edit()?.putString(KEY_CODE_EVENT, CodeEvent.RESTORED.name)?.apply()
            Log.i(TAG, "Pairing code restored from vault (prefs were wiped)")
            notifyCodeEvent(
                "Kopplungscode wiederhergestellt",
                "Die Bridge kann sich erneut verbinden — kein erneutes Kopplungscode nötig."
            )
            return
        }
        val code = generateRandomCode()
        storeEncryptedOrFallbackPlain(code)
        writeVault(code)
        cachedCode = code
        lastEvent = CodeEvent.REGENERATED
        persistEvent(CodeEvent.REGENERATED)
        Log.i(TAG, "Pairing code regenerated (prefs AND vault were empty) — notification sent")
        notifyCodeEvent(
            "Kopplungscode neu erstellt",
            "Prefs + Vault waren leer. Neue Kopplung mit dem Server nötig."
        )
    }

    /**
     * SE2-Umzug (erster Lesen): Klartext-Pref → enc-Pref, danach Klartext
     * LÖSCHEN. Schlägt die Verschlüsselung ab, bleibt der Klartext bewusst
     * stehen (Log) — Besser sichtbar-unsicher als still tot (siehe Header).
     */
    private fun migratePlainToEncrypted(plain: String) {
        cachedCode = plain
        if (storeEncrypted(plain)) {
            Log.i(TAG, "Pairing code verschlüsselt umgezogen (Klartext-Pref gelöscht)")
        } else {
            Log.w(TAG, "Pairing code konnte NICHT verschlüsselt werden — Klartext-Pref bleibt (Keystore-Ausfall)")
        }
    }

    /** enc-Eintrag schreiben + Klartext-Eintrag räumen; true = verschlüsselt gelagert. */
    private fun storeEncrypted(code: String): Boolean {
        val encoded = PairingCodeCipher.encrypt(code)
        if (encoded.isNullOrBlank()) return false
        prefs?.edit()?.putString(KEY_PAIRING_CODE_ENC, encoded)
            ?.remove(KEY_PAIRING_CODE)?.apply()
        return true
    }

    /** Neuer Code: enc-Ablage; wenn unmöglich, letzter Klartext-Fallback (Log). */
    private fun storeEncryptedOrFallbackPlain(code: String) {
        if (!storeEncrypted(code)) {
            prefs?.edit()?.putString(KEY_PAIRING_CODE, code)?.apply()
            Log.w(TAG, "Keystore-Ausfall — Kopplungscode UNVERSCHLÜSSELT in den Prefs (Fallback)")
        }
    }

    fun getCode(): String {
        cachedCode?.let { return it }
        // SE2: enc-Verband zuerst; Klartext-Pref nur als Fallback (Alt-Stand/
        // Keystore-Ausfall), der Umzug läuft je Init über ensureCodeExists.
        val enc = prefs?.getString(KEY_PAIRING_CODE_ENC, "") ?: ""
        PairingCodeCipher.decrypt(enc)?.let {
            cachedCode = it
            return it
        }
        val code = prefs?.getString(KEY_PAIRING_CODE, "") ?: ""
        cachedCode = code
        return code
    }

    /**
     * Bewusstes Neu-Koppeln (nur durch den UI-Button). Aktualisiert die eine
     * SSOT + Vault + sichtbares Event. Die Serverseite (Token in der .env am
     * Relay-Host) muss den neuen Code im nächsten Schritt übernehmen.
     */
    @Synchronized
    fun regenerateCode(): String {
        val code = generateRandomCode()
        storeEncryptedOrFallbackPlain(code)
        writeVault(code)
        cachedCode = code
        persistEvent(CodeEvent.REGENERATED)
        lastEvent = CodeEvent.REGENERATED
        notifyCodeEvent(
            "Neuer Kopplungscode erzeugt",
            "Der Code ist neu — am Server eintragen, damit die Bridge sich koppeln kann."
        )
        return code
    }

    /**
     * W4-D (Multi-Server/Onboarding, Verband je Profil-Wechsel): übernimmt den
     * Code eines Relay-Profils BEWUSST in die EINE SSOT (Prefs + Vault + Cache)
     * — der Singleton PairingManager folgt damit dem AKTIVEN Profil; es gibt
     * weiterhin keinen zweiten Code-Speicher (Vorfall-Wurzel bleibt verbannt).
     *
     * Kein CodeEvent/Notification BEWUSST: ein Profil-Wechsel ist ein
     * Nutzereingang, kein Storage-Vorfall — REGENERATED/RESTORED bleiben
     * Vorfall-Meldungen (die UI-Regenerate-Kette bleibt unverändert).
     *
     * Validierung: trim + nichtleer; die 12-Zeichen-Form von generateRandomCode
     * wird NICHT erzwungen — Relay-Tokens sind je Server eigen gewählt
     * (Literal-Preserve, kein stillschweigendes „Reparieren“ des Tokens).
     */
    @Synchronized
    fun adoptActiveCode(code: String, source: String) {
        val adopted = code.trim()
        if (adopted.isBlank()) return
        storeEncryptedOrFallbackPlain(adopted)
        writeVault(adopted)
        cachedCode = adopted
        Log.i(TAG, "Code adoptiert (Quelle: $source) — SSOT folgt dem aktiven Profil")
    }

    private fun generateRandomCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789" // kein 0/O/1/I (Verwechslung)
        val sb = StringBuilder(CODE_LENGTH)
        repeat(CODE_LENGTH) { sb.append(chars[secureRandom.nextInt(chars.length)]) }
        return sb.toString()
    }

    private fun persistEvent(event: CodeEvent) {
        prefs?.edit()
            ?.putString(KEY_CODE_EVENT, event.name)
            ?.putLong(KEY_CODE_EVENT_AT, System.currentTimeMillis())
            ?.apply()
    }

    // ── Vault: app-privates getDir, überlebt prefs-Wipe durch den Cleaner ──
    private fun vaultFile(): File? {
        val ctx = appContext ?: return null
        return File(ctx.getDir(VAULT_DIR, Context.MODE_PRIVATE), VAULT_FILE)
    }

    private fun readVaultIfPossible(): String? {
        return runCatching {
            val f = vaultFile() ?: return@runCatching null
            if (!f.exists()) return@runCatching null
            val raw = f.readText().trim()
            when (PairingVaultMigration.kind(raw)) {
                PairingVaultMigration.Kind.BLANK -> null
                PairingVaultMigration.Kind.ENCRYPTED -> {
                    // SE16: verschlüsselter Spiegel; nicht entschlüsselbar
                    // (Schlüsselspeicher-Ausfall/Korruption) → fail-closed wie
                    // PairingCodeCipher, die Prefs-Kette trägt dann den Fallback.
                    val code = PairingCodeCipher.decrypt(raw.removePrefix(PairingVaultMigration.ENCRYPTED_PREFIX))
                    if (code.isNullOrBlank()) {
                        Log.w(TAG, "Vault-Spiegel nicht entschlüsselbar — Prefs-Fallback läuft")
                        null
                    } else code
                }
                PairingVaultMigration.Kind.LEGACY_PLAIN -> {
                    // SE16-Umzug BEIM ERSTEN LESEN, ohne Verlust: Klartext
                    // verschlüsseln und neu schreiben. Schlägt die Verschie-
                    // rung ab, bleibt der Klartext bewusst STEHEN (lesbar,
                    // sichtbarer Log) statt stille Todes-Falle (SE2-Verband).
                    val encoded = PairingCodeCipher.encrypt(raw)
                    if (!encoded.isNullOrBlank()) {
                        f.delete()
                        f.writeText(PairingVaultMigration.ENCRYPTED_PREFIX + encoded)
                        Log.i(TAG, "Klartext-Vault-Spiegel verschlüsselt umgezogen (pairing_code.v1)")
                    } else {
                        Log.w(TAG, "Keystore-Ausfall — Klartext-Vault-Spiegel bleibt (lesbar; Umzug beim nächsten Lesen erneut versucht)")
                    }
                    raw
                }
            }
        }.getOrNull()
    }

    private fun writeVault(code: String) {
        runCatching {
            val f = vaultFile() ?: return
            // SE16: der Spiegel lag im Klartext (Befund — SE2 wirkte nur auf
            // die Prefs). Jetzt AES/GCM wie oben; schlägt der Schlüsselspeicher
            // ab, bleibt der Code LESBAR im Spiegel (Klartext, sichtbarer
            // Log-Hinweis) statt still weg zu sterben (Wiederherstellungsweg).
            val content = PairingCodeCipher.encrypt(code)?.let { PairingVaultMigration.ENCRYPTED_PREFIX + it }
                ?: code.also {
                    Log.w(TAG, "Keystore-Ausfall — Vault-Spiegel UNVERSCHLÜSSELT geschrieben (lesbarer Fallback)")
                }
            f.delete()
            f.writeText(content)
        }.onFailure { Log.w(TAG, "Vault-Write fehlgeschlagen: ${it.message}") }
    }

    // ── URL-Vault (Detektiv-F2): Prefs-Wipe überlebt die Server-Adresse mit ──
    // Exakt die Vorfall-Kette: Code im Vault, URL nur in den prefs → nach dem
    // Wipe stellte sich der Code wieder her, verband aber STUMM NICHTS mehr.
    // gleiche getDir-Werkzeuge wie der Code: app-privat, Cleaner-sicher.

    private fun urlVaultFile(): File? {
        val ctx = appContext ?: return null
        return File(ctx.getDir(VAULT_DIR, Context.MODE_PRIVATE), URL_FILE)
    }

    /** Spiegelt die Server-Adresse in den Vault (idempotent, bei jedem Setter-Write). */
    fun saveUrlToVault(url: String) {
        if (url.isBlank()) return
        runCatching {
            val f = urlVaultFile() ?: return
            f.delete()
            f.writeText(url.trim())
        }.onFailure { Log.w(TAG, "URL-Vault-Write fehlgeschlagen: ${it.message}") }
    }

    /**
     * F2-Restore: sind die URL-Prefs WEG (Wipe), hol die aus dem Vault — sichtbar
     * geloggt + benachrichtigt. Liefert die gerettete URL (oder null).
     */
    fun restoreUrlIfPrefsLost(): String? {
        val stored = prefs?.getString(KEY_SERVER_URL, "") ?: ""
        if (stored.isNotBlank()) {
            saveUrlToVault(stored) // Vault-Nachzieh bei jedem legitimen Read
            return null
        }
        val vaultUrl = runCatching {
            val f = urlVaultFile() ?: return@runCatching null
            if (!f.exists()) return@runCatching null
            f.readText().trim().isBlank().let { if (it) null else f.readText().trim() }
        }.getOrNull()
        if (!vaultUrl.isNullOrBlank()) {
            prefs?.edit()?.putString(KEY_SERVER_URL, vaultUrl)?.apply()
            Log.i(TAG, "Server-URL aus dem Vault wiederhergestellt (prefs were wiped)")
            persistEvent(CodeEvent.RESTORED)
            lastEvent = CodeEvent.RESTORED
            notifyCodeEvent(
                "Server-Adresse wiederhergestellt",
                "Die Bridge verbindet automatisch wieder — kein Neuausfüllen nötig."
            )
        }
        return vaultUrl
    }

    // ── Sichtbarkeit: Notification bei jedem Code-Vorgang ──────────────────
    private fun notifyCodeEvent(title: String, text: String) {
        val ctx = appContext ?: return
        runCatching {
            val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    NOTIFY_CHANNEL,
                    "Kopplungscode-Ereignisse",
                    IMPORTANCE_HIGH
                ).apply { description = "Code wiederhergestellt oder neu erstellt" }
                manager.createNotificationChannel(channel)
            }
            // Auf Android 13+ ohne POST_NOTIFICATIONS: bleibt die Notification
            // aus — das Ereignis ist trotzdem in der App-UI sichtbar (Banner).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val contentIntent = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, com.hermesandroid.bridge.MainActivity::class.java)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification: Notification = NotificationCompat.Builder(ctx, NOTIFY_CHANNEL)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentIntent(contentIntent)
                .setAutoCancel(true)
                .build()
            manager.notify(NOTIFY_ID_CODE_EVENT, notification)
        }.onFailure { Log.w(TAG, "Code-Event-Notification fehlgeschlagen: ${it.message}") }
    }

    // ── Device-Vault (W17-F1): per-Install stabile Gerätekennung ────────────
    // Ein-Gerät-pro-Kopplungscode: das Relay registriert die Kennung beim
    // ENDE des WS-Handshakes; desselben Geräts Reconnect (Doze/WLAN-Wechsel)
    // kommt IMMER wieder durch (dieselbe Kennung), ein ANDERES Gerät wird
    // abgewiesen, solange der Slot lebt. Kein Klartext-Geheimnis, aber das
    // gleiche Vault-Muster wie der Code (prefs + getDir("vault")): ein
    // HyperOS-Prefs-Wipe darf die Kennung NICHT still wechseln — sonst sieht
    // das Relay nach dem Wipe ein „anderes“ Gerät.
    private const val KEY_DEVICE_ID = "pairing_device_id"
    private const val DEVICE_FILE = "pairing_device.v1"

    @Volatile
    private var cachedDeviceId: String? = null

    private fun deviceVaultFile(): File? {
        val ctx = appContext ?: return null
        return File(ctx.getDir(VAULT_DIR, Context.MODE_PRIVATE), DEVICE_FILE)
    }

    private fun readDeviceVaultIfPossible(): String? {
        return runCatching {
            val f = deviceVaultFile() ?: return@runCatching null
            if (!f.exists()) return@runCatching null
            val content = f.readText().trim()
            if (content.isNotBlank()) content else null
        }.getOrNull()
    }

    private fun writeDeviceVault(id: String) {
        runCatching {
            val f = deviceVaultFile() ?: return
            f.delete()
            f.writeText(id)
        }.onFailure { Log.w(TAG, "Device-Vault-Write fehlgeschlagen: ${it.message}") }
    }

    /**
     * Stabile Gerätekennung für den WS-Auth-Handshake (X-Device-Id, W17-F1).
     * UUID einmal erzeugt, dann prefs + Vault gespiegelt (Wipe-verband).
     */
    fun deviceId(): String {
        cachedDeviceId?.takeIf { it.isNotBlank() }?.let { return it }
        val stored = prefs?.getString(KEY_DEVICE_ID, "") ?: ""
        if (stored.isNotBlank()) {
            if (readDeviceVaultIfPossible().isNullOrBlank()) writeDeviceVault(stored)
            cachedDeviceId = stored
            return stored
        }
        val vaultId = readDeviceVaultIfPossible()
        if (!vaultId.isNullOrBlank()) {
            prefs?.edit()?.putString(KEY_DEVICE_ID, vaultId)?.apply()
            cachedDeviceId = vaultId
            Log.i(TAG, "Geräte-Kennung aus dem Vault wiederhergestellt (prefs were wiped)")
            return vaultId
        }
        val fresh = UUID.randomUUID().toString()
        prefs?.edit()?.putString(KEY_DEVICE_ID, fresh)?.apply()
        writeDeviceVault(fresh)
        cachedDeviceId = fresh
        Log.i(TAG, "Geräte-Kennung erzeugt (per-Install stabil, W17-F1)")
        return fresh
    }

    /**
     * Validate an incoming request's Authorization header.
     * Expected format: "Bearer <code>".
     * Uses fixed-length padding + MessageDigest.isEqual for constant-time
     * comparison (isEqual short-circuits on unequal lengths, so pad first
     * and compare length after the comparison completes).
     */
    fun validateToken(authHeader: String?): Boolean {
        if (authHeader == null) return false
        // Nur das dokumentierte "Bearer <code>"-Format; nackter Token wird
        // abgelehnt (passt zum Client und zum Python-Relay, beides sendet so).
        if (!authHeader.startsWith("Bearer ")) return false
        val token = authHeader.removePrefix("Bearer ").trim()
        val expected = getCode()
        if (expected.isEmpty()) return false
        val a = token.toByteArray(Charsets.UTF_8)
        val b = expected.toByteArray(Charsets.UTF_8)
        val padLen = maxOf(a.size, b.size, 256)
        return MessageDigest.isEqual(a.copyOf(padLen), b.copyOf(padLen)) && a.size == b.size
    }
}

/**
 * SE16 (07.12.2026): Der Vault-Spiegel (`app_vault/pairing_code.v1`) schrieb
 * den Kopplungscode noch im KLARTEXT — die SE2-Verschlüsselung (06e67a5)
 * wirkte nur auf die Prefs, der Befund. Ab jetzt liegt der Spiegel ver-
 * schlüsselt ab ([ENCRYPTED_PREFIX] + Base64(iv||ct) vom PairingCodeCipher);
 * alter Klartext wird BEIM ERSTEN LESEN ohne Verlust umgezogen (siehe
 * PairingManager.readVaultIfPossible). Die Vorab-Entscheidung (markiert
 * verschlüsselt vs. Alt-Klartext) ist die REINE Funktion unten — ohne
 * Android-Deps, damit die Migrationsmatrix JVM-seitig rot/grün beweisbar
 * ist (Vorlage: PairingCodeMigration aus SE2).
 */
object PairingVaultMigration {

    /** Präfix des verschlüsselten Spiegels; Alt-Klartext enthält es nie (Alphabet A-Z/2-9). */
    const val ENCRYPTED_PREFIX = "enc1:"

    /** Was im Roh-Inhalt des Spiegels steckt. */
    enum class Kind {
        /** Leer (Whitespace) → kein Rückgriff möglich. */
        BLANK,

        /** Markiert verschlüsselt (enc1:-Präfix) → entschlüsseln. */
        ENCRYPTED,

        /** Alt-Stand Klartext (kein Präfix) → beim Lesen umziehen. */
        LEGACY_PLAIN,
    }

    fun kind(rawContent: String?): Kind {
        val raw = rawContent?.trim().orEmpty()
        return when {
            raw.isEmpty() -> Kind.BLANK
            raw.startsWith(ENCRYPTED_PREFIX) -> Kind.ENCRYPTED
            else -> Kind.LEGACY_PLAIN
        }
    }

    /** Same-Verband als String (für Logs/Tests ohne Enum-Import). */
    fun kindAsName(rawContent: String?): String = when (kind(rawContent)) {
        Kind.BLANK -> "BLANK"
        Kind.ENCRYPTED -> "ENCRYPTED"
        Kind.LEGACY_PLAIN -> "LEGACY_PLAIN"
    }
}