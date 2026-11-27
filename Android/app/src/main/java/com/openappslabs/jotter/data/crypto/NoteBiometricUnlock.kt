/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Jotter
 *
 * Jotter is free software: you can redistribute it and/or modify it under the terms of the
 * GNU General Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * Jotter is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY;
 * without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Jotter.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package com.openappslabs.jotter.data.crypto

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Android-only shortcut to unlock a password-protected note with a fingerprint.
 *
 * A biometric reading cannot derive the note's key, so the key is kept wrapped
 * by a secret in the Android Keystore that only becomes usable after a strong
 * biometric authentication. The wrapped blob lives in app-private
 * SharedPreferences and never enters the synced database: another device (or
 * the desktop) still needs the note password.
 *
 * [prepareEnrollment] and [prepareUnlock] hand a [Cipher] to
 * `BiometricPrompt.authenticate(promptInfo, CryptoObject(cipher))`; only after
 * the user authenticates may the returned cipher be used to seal or unwrap the
 * note key.
 */
object NoteBiometricUnlock {

    private const val KEY_ALIAS = "atena_note_biometric_unlock"
    private const val PREFS_NAME = "note_biometric_keys"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    /** Cipher prepared for the biometric prompt, with the blob it belongs to. */
    data class Sealed(val cipher: Cipher, val stored: ByteArray)

    /** `true` when the device has an enrolled strong biometric (fingerprint/face). */
    fun isAvailable(context: Context): Boolean = runCatching {
        BiometricManager.from(context)
            .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
            BiometricManager.BIOMETRIC_SUCCESS
    }.getOrDefault(false)

    fun isEnrolled(context: Context, noteId: Int): Boolean =
        noteId > 0 && prefs(context).contains(noteId.toString())

    fun forget(context: Context, noteId: Int) {
        if (noteId > 0) prefs(context).edit().remove(noteId.toString()).apply()
    }

    /** Drops every wrapped key and the Keystore secret that protects them. */
    fun forgetAll(context: Context) {
        prefs(context).edit().clear().apply()
        runCatching { keyStore().deleteEntry(KEY_ALIAS) }
    }

    /**
     * Cipher to seal the note key, to be handed to the biometric prompt.
     * Returns `null` when the Keystore cannot serve a key (for example after
     * the biometric enrollment changed).
     */
    fun prepareEnrollment(context: Context): Cipher? = try {
        Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, biometricKey())
        }
    } catch (e: KeyPermanentlyInvalidatedException) {
        forgetAll(context)
        null
    } catch (e: Exception) {
        null
    }

    /** Wraps [key] with the cipher authenticated by the biometric prompt. */
    fun seal(cipher: Cipher, key: SecretKey): ByteArray? = runCatching {
        cipher.iv + cipher.doFinal(key.encoded)
    }.getOrNull()

    /** Persists the wrapped key for [noteId]. */
    fun store(context: Context, noteId: Int, sealed: ByteArray) {
        if (noteId <= 0 || sealed.isEmpty()) return
        prefs(context).edit()
            .putString(noteId.toString(), Base64.getEncoder().encodeToString(sealed))
            .apply()
    }

    /**
     * Reads the wrapped key of [noteId] and prepares the cipher that the
     * biometric prompt has to authenticate. `null` means there is nothing to
     * unwrap (or the Keystore entry is gone), so the password is the only way.
     */
    fun prepareUnlock(context: Context, noteId: Int): Sealed? {
        if (noteId <= 0) return null
        return try {
            val stored = prefs(context).getString(noteId.toString(), null)
                ?.let { Base64.getDecoder().decode(it) }
                ?: return null
            if (stored.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(
                    Cipher.DECRYPT_MODE,
                    biometricKey(),
                    GCMParameterSpec(TAG_BITS, stored.copyOfRange(0, IV_BYTES))
                )
            }
            Sealed(cipher, stored)
        } catch (e: KeyPermanentlyInvalidatedException) {
            forgetAll(context)
            null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Recovers the note key with the cipher authenticated by the biometric
     * prompt. `null` means the ciphertext did not authenticate (the stored key
     * belongs to another Keystore secret), so the caller should forget it.
     */
    fun unwrap(sealed: Sealed): SecretKey? = runCatching {
        val clear = sealed.cipher.doFinal(sealed.stored.copyOfRange(IV_BYTES, sealed.stored.size))
        SecretKeySpec(clear, "AES")
    }.getOrNull()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /**
     * Keystore secret that may only be used right after a strong biometric
     * authentication. Adding or removing a fingerprint invalidates it, which
     * is why callers must treat a `null` cipher as "enroll again".
     */
    private fun biometricKey(): SecretKey {
        val keyStore = keyStore()
        val existing = runCatching {
            (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
        }.getOrNull()
        if (existing != null) return existing

        // A key that cannot be read anymore is useless: start from scratch.
        runCatching { keyStore.deleteEntry(KEY_ALIAS) }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            spec.setUserAuthenticationValidityDurationSeconds(-1)
        }
        spec.setInvalidatedByBiometricEnrollment(true)
        generator.init(spec.build())
        return generator.generateKey()
    }
}
