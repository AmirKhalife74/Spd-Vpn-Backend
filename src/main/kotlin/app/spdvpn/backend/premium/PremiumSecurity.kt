package app.spdvpn.backend.premium

import java.security.SecureRandom
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AdminLogin(val token: String, val data: AdminSessionData)
internal class AdminPrincipal(val id: String, val username: String, val csrf: String, val expiresAt: Long)
internal class TokenPair(val access: String, val accessExpiry: Long, val refresh: String, val refreshExpiry: Long)

class PremiumSecurity(private val db: PremiumDatabase, private val config: PremiumConfig,
    private val passwords: PasswordHasher, private val clock: () -> Long = System::currentTimeMillis) {
    private val random = SecureRandom()
    private var dummyHash = ""
    suspend fun initialize() {
        dummyHash = passwords.hash(token())
        db.tx { it.exec("DELETE FROM refresh_replays WHERE expires_at<=?", clock()) }
    }
    suspend fun bootstrap(username: String, password: String) {
        val normalized = normalizeUsername(username)
        val hash = passwords.hash(password)
        db.tx { c ->
            if (c.rows("SELECT COUNT(*) FROM administrators") { it.getInt(1) }.single() != 0)
                conflict("مدیر اولیه قبلاً ساخته شده؛ bootstrap فقط یک بار مجاز است")
            c.exec("INSERT INTO administrators(id,username,password_hash,created_at) VALUES (?,?,?,?)",
                UUID.randomUUID().toString(), normalized, hash, clock())
            db.audit(c, "bootstrap-cli", "ADMIN_BOOTSTRAPPED", clock())
        }
    }
    private fun token(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
    private suspend fun throttle(scope: String, username: String, ip: String) {
        val now = clock()
        db.tx { c ->
            c.exec("DELETE FROM login_attempts WHERE at<=?", now - 900_000)
            val keys = listOf("$scope:global" to 100, "$scope:ip:${sha256(ip)}" to 20,
                "$scope:name:${sha256(username)}" to 5)
            keys.forEach { (key, limit) ->
                if (c.rows("SELECT COUNT(*) FROM login_attempts WHERE scope=?", key) { it.getInt(1) }.single() >= limit)
                    throw PremiumProblem(429, "LOGIN_RATE_LIMITED", "تلاش زیاد؛ بعداً دوباره امتحان کنید")
            }
            keys.forEach { (key, _) -> c.exec("INSERT INTO login_attempts(scope,at) VALUES (?,?)", key, now) }
        }
    }
    internal suspend fun loginAdmin(request: CredentialsRequest, ip: String): AdminLogin {
        val username = request.username.trim().lowercase(java.util.Locale.ROOT).take(256)
        throttle("admin", username, ip)
        val record = db.tx { c -> c.rows("SELECT id,username,password_hash FROM administrators WHERE username=?", username) {
            Triple(it.getString(1), it.getString(2), it.getString(3)) }.singleOrNull() }
        val valid = passwords.verify(request.password, record?.third ?: dummyHash)
        if (!valid || record == null) throw PremiumProblem(401, "INVALID_CREDENTIALS", "نام کاربری یا رمز معتبر نیست")
        val raw = token(); val csrf = token(); val expiry = clock() + config.adminSessionMillis
        db.tx { c ->
            c.exec("DELETE FROM admin_sessions WHERE expires_at<=?", clock())
            c.exec("INSERT INTO admin_sessions(token_hash,admin_id,csrf,expires_at) VALUES (?,?,?,?)", sha256(raw), record.first, csrf, expiry)
            c.exec("DELETE FROM login_attempts WHERE scope=?", "admin:name:${sha256(username)}")
            db.audit(c, record.second, "ADMIN_LOGIN", clock())
        }
        return AdminLogin(raw, AdminSessionData(record.second, csrf, expiry))
    }
    internal suspend fun admin(raw: String?, csrf: String? = null, mutation: Boolean = false): AdminPrincipal {
        if (!safeToken(raw)) unauthorized()
        val principal = db.tx { c -> c.rows(
            "SELECT a.id,a.username,s.csrf,s.expires_at FROM admin_sessions s JOIN administrators a ON a.id=s.admin_id WHERE s.token_hash=? AND s.expires_at>?",
            sha256(raw!!), clock()) { AdminPrincipal(it.getString(1), it.getString(2), it.getString(3), it.getLong(4)) }.singleOrNull() }
            ?: unauthorized()
        if (mutation && (csrf == null || !MessageDigest.isEqual(principal.csrf.toByteArray(), csrf.toByteArray())))
            throw PremiumProblem(403, "CSRF_INVALID", "درخواست مدیریتی معتبر نیست")
        return principal
    }
    internal suspend fun logoutAdmin(raw: String?, actor: String) = db.tx { c ->
        c.exec("DELETE FROM admin_sessions WHERE token_hash=?", sha256(raw.orEmpty()))
        db.audit(c, actor, "ADMIN_LOGOUT", clock())
    }
    internal suspend fun loginUser(request: CredentialsRequest, ip: String): Pair<String, TokenPair> {
        val username = request.username.trim().lowercase(java.util.Locale.ROOT).take(256)
        throttle("account", username, ip)
        val account = db.tx { db.byUsername(it, username) }
        val valid = passwords.verify(request.password, account?.passwordHash ?: dummyHash)
        if (!valid || account == null) throw PremiumProblem(401, "INVALID_CREDENTIALS", "نام کاربری یا رمز معتبر نیست")
        val installation = installationHash(request.installationCredential)
        // Expired and disabled accounts can still sign in to see their subscription status.
        val pair = newTokenPair()
        db.tx { c ->
            // Acquire SQLite's writer lock before reading counters or the account policy.
            c.exec("DELETE FROM login_attempts WHERE scope=?", "account:name:${sha256(username)}")
            val current = db.account(c, account.id)
            if (current.passwordHash != account.passwordHash) unauthorized()
            val limit = current.maxActiveDevices.takeIf { config.enforceLoginDeviceLimits }
            if (installation == null && limit != null)
                throw PremiumProblem(409, "ACCOUNT_DEVICE_CLIENT_UPGRADE_REQUIRED", "برای ورود، برنامه را به‌روز کنید")
            val session = c.rows(
                "SELECT id,revoked_at FROM user_sessions WHERE account_id=? AND installation_hash=?", current.id, installation
            ) { it.getString(1) to it.nullLong("revoked_at") }.singleOrNull()
            if (session?.second != null) unauthorized()
            if (session == null && limit != null) {
                val count = c.rows("""SELECT COUNT(*) FROM user_sessions WHERE account_id=? AND revoked_at IS NULL
                    AND (installation_hash IS NOT NULL OR refresh_expires_at>?)""", current.id, clock()) { it.getInt(1) }.single()
                if (count >= limit)
                    throw PremiumProblem(409, "ACCOUNT_DEVICE_LIMIT_REACHED", "سقف دستگاه‌های مجاز این حساب پر شده است")
            }
            c.exec("DELETE FROM user_sessions WHERE installation_hash IS NULL AND refresh_expires_at<=?", clock())
            if (session == null) {
                c.exec("""INSERT INTO user_sessions(id,account_id,access_hash,refresh_hash,access_expires_at,
                    refresh_expires_at,installation_hash,last_activity_at) VALUES (?,?,?,?,?,?,?,?)""",
                    UUID.randomUUID().toString(), current.id, sha256(pair.access), sha256(pair.refresh),
                    pair.accessExpiry, pair.refreshExpiry, installation, clock())
            } else {
                c.exec("DELETE FROM refresh_replays WHERE session_id=?", session.first)
                c.exec("""UPDATE user_sessions SET access_hash=?,refresh_hash=?,access_expires_at=?,refresh_expires_at=?,
                    last_activity_at=? WHERE id=?""", sha256(pair.access), sha256(pair.refresh),
                    pair.accessExpiry, pair.refreshExpiry, clock(), session.first)
            }
        }
        return account.id to pair
    }
    private fun newTokenPair() = TokenPair(token(), clock() + config.accessMillis, token(), clock() + config.refreshMillis)

    private fun installationHash(credential: String?): String? = credential?.let {
        if (!safeToken(it)) unauthorized()
        sha256(it)
    }

    internal suspend fun refresh(raw: String, credential: String? = null, operation: String? = null): Pair<String, TokenPair> {
        if (!safeToken(raw)) unauthorized()
        val installation = installationHash(credential)
        if (operation != null && (!safeToken(operation) || installation == null)) unauthorized()
        val oldHash = sha256(raw)
        val operationHash = operation?.let(::sha256)
        return db.tx { c ->
            val now = clock()
            // Take SQLite's writer lock before checking the current token or an earlier result.
            c.exec("DELETE FROM refresh_replays WHERE expires_at<=?", now)
            if (operation != null && credential != null) {
                val replay = c.rows("""SELECT s.account_id,s.refresh_hash,s.access_expires_at,s.refresh_expires_at,r.nonce
                    FROM refresh_replays r JOIN user_sessions s ON s.id=r.session_id
                    WHERE r.previous_refresh_hash=? AND r.operation_hash=? AND s.installation_hash=?
                    AND s.revoked_at IS NULL AND s.refresh_expires_at>?""", oldHash, operationHash, installation, now) {
                    val pair = replayTokens(raw, credential, operation, it.getString("nonce"),
                        it.getLong("access_expires_at"), it.getLong("refresh_expires_at"))
                    if (sha256(pair.refresh) != it.getString("refresh_hash")) unauthorized()
                    it.getString("account_id") to pair
                }.singleOrNull()
                if (replay != null) return@tx replay
            }
            val current = c.rows("""SELECT id,account_id FROM user_sessions WHERE refresh_hash=? AND refresh_expires_at>?
                AND installation_hash IS ? AND revoked_at IS NULL""", oldHash, now, installation) {
                it.getString(1) to it.getString(2)
            }.singleOrNull() ?: return@tx null
            if (operationHash != null && c.rows("SELECT 1 FROM refresh_replays WHERE session_id=? AND operation_hash=?",
                    current.first, operationHash) { it.getInt(1) }.isNotEmpty()) return@tx null
            val nonce = operation?.let { token() }
            val pair = if (operation != null && credential != null && nonce != null)
                replayTokens(raw, credential, operation, nonce, now + config.accessMillis, now + config.refreshMillis)
            else newTokenPair()
            c.exec("""UPDATE user_sessions SET access_hash=?,refresh_hash=?,access_expires_at=?,refresh_expires_at=?,
                last_activity_at=? WHERE id=?""", sha256(pair.access), sha256(pair.refresh),
                pair.accessExpiry, pair.refreshExpiry, now, current.first)
            c.exec("DELETE FROM refresh_replays WHERE session_id=?", current.first)
            if (nonce != null) c.exec("""INSERT INTO refresh_replays(session_id,previous_refresh_hash,operation_hash,nonce,expires_at)
                VALUES (?,?,?,?,?)""", current.first, oldHash, operationHash, nonce,
                minOf(pair.refreshExpiry, now + 86_400_000L))
            current.second to pair
        } ?: unauthorized()
    }

    // The database only holds digests and a public nonce. Reconstruct the result
    // using the original high-entropy refresh token and installation credential.
    private fun replayTokens(raw: String, credential: String, operation: String, nonce: String,
        accessExpiry: Long, refreshExpiry: Long): TokenPair {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(raw.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
        fun derive(kind: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(
            mac.doFinal("SPD-refresh-v1:$kind:$credential:$operation:$nonce".toByteArray(Charsets.US_ASCII)))
        return TokenPair(derive("access"), accessExpiry, derive("refresh"), refreshExpiry)
    }
    internal suspend fun owner(raw: String?): String {
        if (!safeToken(raw)) unauthorized()
        return db.tx { c -> c.rows("""SELECT account_id FROM user_sessions WHERE access_hash=? AND access_expires_at>?
            AND refresh_expires_at>? AND revoked_at IS NULL""",
            sha256(raw!!), clock(), clock()) { it.getString(1) }.singleOrNull() } ?: unauthorized()
    }
    internal suspend fun logoutUser(refresh: String, credential: String? = null, operation: String? = null) {
        if (!safeToken(refresh)) unauthorized()
        val installation = installationHash(credential)
        if (operation != null && (!safeToken(operation) || installation == null)) unauthorized()
        val hash = sha256(refresh)
        db.tx { c ->
            c.exec("DELETE FROM user_sessions WHERE refresh_hash=? AND installation_hash IS ? AND revoked_at IS NULL",
                hash, installation)
            if (operation != null) {
                c.exec("""DELETE FROM user_sessions WHERE installation_hash=? AND revoked_at IS NULL AND id=(
                    SELECT session_id FROM refresh_replays WHERE previous_refresh_hash=? AND operation_hash=? AND expires_at>?
                )""", installation, hash, sha256(operation), clock())
            }
        }
    }
    internal suspend fun loginDevices(id: String): LoginDevices = db.tx { c ->
        db.account(c, id)
        LoginDevices(c.rows("""SELECT id,last_activity_at,installation_hash FROM user_sessions
            WHERE account_id=? AND revoked_at IS NULL AND (installation_hash IS NOT NULL OR refresh_expires_at>?)
            ORDER BY last_activity_at DESC,id""", id, clock()) {
            LoginDevice(it.getString(1), it.nullLong("last_activity_at"), it.getString("installation_hash") == null)
        }, config.enforceLoginDeviceLimits)
    }
    internal suspend fun revokeLoginDevice(id: String, sessionId: String, actor: String) = db.tx { c ->
        val now = clock()
        if (c.exec("""UPDATE user_sessions SET revoked_at=? WHERE id=? AND account_id=? AND revoked_at IS NULL
            AND (installation_hash IS NOT NULL OR refresh_expires_at>?)""", now, sessionId, id, now) == 0) missing()
        c.exec("DELETE FROM refresh_replays WHERE session_id=?", sessionId)
        db.audit(c, actor, "LOGIN_DEVICE_REVOKED:$sessionId", now, id)
    }
    internal suspend fun changePassword(id: String, password: String, actor: String) {
        val hash = passwords.hash(password)
        db.tx { c ->
            db.account(c, id)
            c.exec("UPDATE accounts SET password_hash=? WHERE id=?", hash, id)
            c.exec("DELETE FROM user_sessions WHERE account_id=?", id)
            db.audit(c, actor, "APP_PASSWORD_CHANGED", clock(), id)
        }
    }
    private fun safeToken(raw: String?) = raw != null && raw.matches(Regex("[A-Za-z0-9_-]{43}"))
}
