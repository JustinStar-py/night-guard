package ir.yazd.guard

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Password is stored in credential-encrypted storage; never in direct-boot metadata. */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("secret", Context.MODE_PRIVATE)
    private val rng = SecureRandom()

    fun isConfigured(): Boolean = prefs.contains("pw_hash")

    @Synchronized fun configure(password: CharArray) {
        require(password.size >= 12) { "رمز باید حداقل ۱۲ کاراکتر باشد" }
        val salt = ByteArray(24).also(rng::nextBytes)
        val hash = derive(password, salt)
        check(prefs.edit()
            .putString("pw_salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            .putString("pw_hash", Base64.encodeToString(hash, Base64.NO_WRAP))
            .putInt("fails", 0)
            .putLong("until_elapsed", 0L)
            .putLong("until_wall", 0L)
            .putLong("blocked_at_elapsed", 0L).commit())
        hash.fill(0)
    }

    @Synchronized fun verify(password: CharArray): Boolean {
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val startElapsed = prefs.getLong("blocked_at_elapsed", -1L)
        val sameBoot = startElapsed >= 0L && elapsed >= startElapsed
        val blockedByMonotonic = sameBoot && elapsed < prefs.getLong("until_elapsed", 0L)
        val blockedByWall = wall < prefs.getLong("until_wall", 0L)
        if (blockedByMonotonic || blockedByWall) return false
        val saltString = prefs.getString("pw_salt", null) ?: return false
        val hashString = prefs.getString("pw_hash", null) ?: return false
        val salt = Base64.decode(saltString, Base64.NO_WRAP)
        val stored = Base64.decode(hashString, Base64.NO_WRAP)
        val candidate = derive(password, salt)
        val okay = MessageDigest.isEqual(stored, candidate)
        candidate.fill(0)
        val attempts = if (okay) 0 else prefs.getInt("fails", 0) + 1
        val delay = if (attempts >= 5) 60L * 60_000L else 0L
        check(prefs.edit().putInt("fails", attempts)
            .putLong("until_elapsed", if (delay > 0) elapsed + delay else 0L)
            .putLong("until_wall", if (delay > 0) wall + delay else 0L)
            .putLong("blocked_at_elapsed", if (delay > 0) elapsed else 0L).commit())
        return okay
    }

    private fun derive(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, 210_000, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
}
