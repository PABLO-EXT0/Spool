package dev.pabloext0.spool.data

import android.content.Context
import dev.pabloext0.spool.link.AppLockHasher

enum class LockVerifyResult {
    UNLOCKED_REAL,
    UNLOCKED_DECOY,
    DENIED,
}

/**
 * Manages optional local password lock for Spool, including an optional decoy
 * password that opens an empty decoy vault. Arbitrary wrong passwords always
 * return [LockVerifyResult.DENIED].
 */
class AppLockManager(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(): Boolean =
        prefs.getBoolean(KEY_ENABLED, false) && !prefs.getString(KEY_MAIN_HASH, null).isNullOrBlank()

    fun hasDecoy(): Boolean =
        isEnabled() && !prefs.getString(KEY_DECOY_HASH, null).isNullOrBlank()

    fun verify(password: String): LockVerifyResult {
        if (!isEnabled()) return LockVerifyResult.UNLOCKED_REAL
        val mainHash = prefs.getString(KEY_MAIN_HASH, null) ?: return LockVerifyResult.DENIED
        if (AppLockHasher.verifyPassword(password, mainHash)) {
            return LockVerifyResult.UNLOCKED_REAL
        }
        val decoyHash = prefs.getString(KEY_DECOY_HASH, null)
        if (!decoyHash.isNullOrBlank() && AppLockHasher.verifyPassword(password, decoyHash)) {
            return LockVerifyResult.UNLOCKED_DECOY
        }
        return LockVerifyResult.DENIED
    }

    fun configure(mainPassword: String, decoyPassword: String?) {
        require(mainPassword.isNotBlank() && mainPassword.length >= MIN_PASSWORD_LENGTH) {
            "Main password must be at least $MIN_PASSWORD_LENGTH characters"
        }
        val trimmedDecoy = decoyPassword?.takeIf { it.isNotBlank() }
        if (trimmedDecoy != null) {
            require(trimmedDecoy != mainPassword) {
                "Decoy password must be different from the main password"
            }
        }
        val mainHash = AppLockHasher.hashPassword(mainPassword)
        val decoyHash = trimmedDecoy?.let { AppLockHasher.hashPassword(it) }
        prefs.edit()
            .putBoolean(KEY_ENABLED, true)
            .putString(KEY_MAIN_HASH, mainHash)
            .apply {
                if (decoyHash != null) {
                    putString(KEY_DECOY_HASH, decoyHash)
                } else {
                    remove(KEY_DECOY_HASH)
                }
            }
            .apply()
    }

    fun disable() {
        prefs.edit()
            .remove(KEY_ENABLED)
            .remove(KEY_MAIN_HASH)
            .remove(KEY_DECOY_HASH)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "spool_app_lock"
        private const val KEY_ENABLED = "lock_enabled"
        private const val KEY_MAIN_HASH = "lock_main_hash"
        private const val KEY_DECOY_HASH = "lock_decoy_hash"
        private const val MIN_PASSWORD_LENGTH = 4
    }
}
