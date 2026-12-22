package it.sergio.scadenze

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import java.security.MessageDigest

/**
 * Cosa c'è in casa (frigo, freezer, dispensa), da leggere per l'app Piano vegano quando prepara il menù.
 * Risponde solo a Piano vegano firmata con la sua chiave: le altre app ricevono un rifiuto.
 * Passa nome, marca, posto, scadenza, quantità e data di apertura: niente foto né lista della spesa.
 * In scrittura accetta solo voci per la lista della spesa (…/spesa), che la pagina importa quando si apre.
 */
class DispensaProvider : ContentProvider() {

    override fun onCreate() = true

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val c = context ?: throw SecurityException("Contesto assente")
        if (!fidata(c, Binder.getCallingUid())) throw SecurityException("Questa app non può leggere le Scadenze")
        return MatrixCursor(arrayOf("json")).apply { addRow(arrayOf(Reminders.dispensaJson(c))) }
    }

    /** Vero solo se chi chiede è Piano vegano con la firma giusta. */
    private fun fidata(c: Context, uid: Int): Boolean {
        val pm = c.packageManager
        val pkgs = pm.getPackagesForUid(uid) ?: return false
        if (PIANO_VEGANO !in pkgs) return false
        return try { firme(pm, PIANO_VEGANO).any { sha256(it) == FIRMA_PIANO_VEGANO } } catch (e: Exception) { false }
    }

    @Suppress("DEPRECATION")
    private fun firme(pm: PackageManager, pkg: String): Array<Signature> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo ?: return emptyArray()
            return (if (info.hasMultipleSigners()) info.apkContentsSigners else info.signingCertificateHistory) ?: emptyArray()
        }
        return pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures ?: emptyArray()
    }

    private fun sha256(s: Signature) =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Voci per la spesa: "json" = [{"n":nome,"q":quantità,"via":true se va tolta}]. null se non accettate. */
    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        val c = context ?: return null
        if (!fidata(c, Binder.getCallingUid())) throw SecurityException("Questa app non può scrivere nelle Scadenze")
        if (uri.path != "/spesa") return null
        val json = values?.getAsString("json") ?: return null
        return if (Reminders.accodaSpesa(c, json)) uri else null
    }

    // Il resto non si può modificare né cancellare da qui
    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        private const val PIANO_VEGANO = "it.sergio.pianovegano"
        // Impronta SHA-256 del certificato che firma Piano vegano (è pubblica, non è un segreto)
        private const val FIRMA_PIANO_VEGANO = "55945e3ed0ee236d2b08eb140c93057934d68d6fc0105af98d4d47023ffc5b7b"
    }
}
